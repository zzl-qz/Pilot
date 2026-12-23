package com.pilot.core.tool.search;

import com.pilot.core.http.BoundedHttp;
import com.pilot.core.tool.search.WebSearchConfig.PublicSources;
import com.pilot.core.tool.search.WebSearchModels.ProviderOutcome;
import com.pilot.core.tool.search.WebSearchModels.SearchHit;
import com.pilot.core.tool.search.WebSearchModels.SearchRequest;
import com.pilot.kit.schema.SchemaGen;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Authenticator;
import java.net.ConnectException;
import java.net.CookieHandler;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 不依赖本地回环套接字的单元测试，确保在 Windows JDK 25 上也能完整验证拆分后的搜索客户端、重排器、格式化器与网页正文提取器
 */
class WebSearchRefactorTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void argsRecordsAndChecksGuardrailsStayIntact() {
        assertTrue(WebSearchTool.Args.class.isRecord());
        assertTrue(WebFetchTool.Args.class.isRecord());
        assertFalse(SchemaGen.of(WebSearchTool.Args.class).isEmpty());
        assertFalse(SchemaGen.of(WebFetchTool.Args.class).isEmpty());

        assertThrows(IllegalArgumentException.class,
                () -> new WebSearchConfig(WebSearchProvider.AUTO, "", null, null, Duration.ZERO, false, Map.of(), null));
        assertThrows(IllegalArgumentException.class,
                () -> new WebSearchTool((Supplier<HttpClient>) null, mapper,
                        () -> WebSearchConfig.searxngOnly(WebSearchConfig.DEFAULT_ENDPOINT, Duration.ofSeconds(5))));
        assertThrows(IllegalArgumentException.class,
                () -> new WebFetchTool((Supplier<HttpClient>) null));
    }

    @Test
    void configMasksSecretsAndResolvesAutoProvidersAndFingerprints() {
        WebSearchConfig cfg = new WebSearchConfig(
                WebSearchProvider.AUTO,
                "tvly-secret-token-123456",
                URI.create("https://api.tavily.com/search/"),
                URI.create("http://127.0.0.1:8888/"),
                Duration.ofSeconds(10),
                true,
                Map.of(WebSearchProvider.BOCHA, "bocha-key-999999"),
                PublicSources.DEFAULT,
                Map.of(WebSearchProvider.BOCHA, URI.create("https://proxy.example/bocha/")));

        assertEquals(List.of(WebSearchProvider.BOCHA, WebSearchProvider.TAVILY), cfg.configuredApiProviders());
        assertEquals(WebSearchProvider.BOCHA, cfg.resolveAutoApiProvider());
        assertEquals("bocha-key-999999", cfg.resolveApiKey(WebSearchProvider.BOCHA));
        assertEquals("tvly-secret-token-123456", cfg.resolveApiKey(WebSearchProvider.TAVILY));
        assertEquals(URI.create("https://proxy.example/bocha"), cfg.resolveEndpoint(WebSearchProvider.BOCHA));
        assertEquals(URI.create("https://api.tavily.com/search"), cfg.resolveEndpoint(WebSearchProvider.TAVILY));
        assertFalse(cfg.toString().contains("tvly-secret-token-123456"));
        assertFalse(cfg.toString().contains("bocha-key-999999"));
        assertNotEquals(cfg.fingerprintFor(WebSearchProvider.BOCHA), cfg.fingerprintFor(WebSearchProvider.TAVILY));
        assertEquals("••••", WebSearchConfig.maskSecret("short"));
        assertEquals(WebSearchProvider.SERPER, WebSearchProvider.parse("serper"));
        assertThrows(IllegalArgumentException.class, () -> WebSearchProvider.parse("unknown-engine"));
    }

    @Test
    void searxngAndCommercialClientsHandleParsingRetryAndKeyScrubbing() throws Exception {
        AtomicInteger bochaFlakyAttempts = new AtomicInteger();
        AtomicReference<String> serperUri = new AtomicReference<>();
        StubHttpClient client = new StubHttpClient(req -> {
            String path = req.uri().getPath();
            String body = readRequestBody(req);
            return switch (path) {
                case "/search" -> okJson("""
                        {
                          "answers": ["Spring Boot 3 requires Java 17+"],
                          "infoboxes": [{"infobox": "Spring", "content": "Java Framework", "urls": [{"url": "https://spring.io"}]}],
                          "suggestions": ["spring boot 3"],
                          "unresponsive_engines": [["baidu", "timeout"]],
                          "results": [
                            {"title": "Docs", "url": "https://docs.spring.io/boot/?utm_source=x#top", "content": "Short", "publishedDate": "2025-05-01T10:00:00", "engines": ["bing"], "score": 1.0},
                            {"title": "Spring Boot Official Docs", "url": "https://docs.spring.io/boot", "content": "Full official Spring Boot docs", "engines": ["google"], "score": 1.0},
                            {"title": "Off-Domain", "url": "https://other.example/x", "content": "Noise", "engines": ["bing"], "score": 2.0}
                          ]
                        }
                        """);
                case "/bocha" -> {
                    assertTrue(body.contains("\"freshness\":\"oneWeek\""));
                    if (bochaFlakyAttempts.incrementAndGet() == 1) {
                        yield StubResponse.of(503, "busy");
                    }
                    yield okJson("""
                            {"data":{"webPages":{"value":[{"name":"博查命中","url":"https://bocha.example/1","summary":"中文摘要","datePublished":"2026-03-01T00:00:00Z"}]}}}
                            """);
                }
                case "/bocha-401" -> StubResponse.of(401, "bad key bocha-super-secret-xyz");
                case "/tavily" -> {
                    assertTrue(body.contains("\"include_domains\":[\"docs.spring.io\"]"));
                    yield okJson("""
                            {"answer":"Tavily direct","results":[{"title":"Tavily Hit","url":"https://docs.spring.io/t","content":"Snippet","published_date":"2026-04-02","score":0.9}]}
                            """);
                }
                case "/brave" -> {
                    assertTrue(req.uri().getRawQuery().contains("freshness=pd"));
                    yield okJson("""
                            {"web":{"results":[{"title":"Brave <b>Hit</b>","url":"https://brave.example/1","description":"A &amp; B","page_age":"2026-05-03T10:00:00"}]},"infobox":{"results":[{"title":"Brave","description":"Private search"}]}}
                            """);
                }
                case "/serper/news" -> {
                    serperUri.set(req.uri().toString());
                    yield okJson("""
                            {"answerBox":{"answer":"Serper ans"},"knowledgeGraph":{"title":"KG","description":"Desc"},"news":[{"title":"News Hit","link":"https://news.example/1","snippet":"Breaking","date":"1 hour ago"}],"relatedSearches":[{"query":"next"}]}
                            """);
                }
                case "/exa" -> {
                    assertTrue(body.contains("\"category\":\"research paper\""));
                    yield okJson("""
                            {"results":[{"title":"Exa Paper","url":"https://arxiv.org/abs/2601.00001","highlights":["First highlight"],"publishedDate":"2026-01-15T00:00:00Z","score":0.88}]}
                            """);
                }
                default -> StubResponse.of(404, "not found");
            };
        });

        URI base = URI.create("http://mock.local");
        WebSearchTool searx = new WebSearchTool(client, mapper, base);
        WebSearchTool.SearchReport searxReport = searx.executeDetailed(Map.of(
                "query", "spring boot", "category", "it", "time_range", "week", "language", "zh",
                "site", "https://docs.spring.io/guide", "page", 2));
        assertTrue(searxReport.ok());
        assertEquals(1, searxReport.hits().size());
        assertEquals("Spring Boot Official Docs", searxReport.hits().get(0).title());
        assertEquals(List.of("bing", "google"), searxReport.hits().get(0).engines());
        assertTrue(searxReport.formattedText().contains("baidu(timeout)"));

        // Bocha retries transient 503 once and succeeds on attempt 2
        WebSearchTool bocha = new WebSearchTool(client, mapper, new WebSearchConfig(
                WebSearchProvider.BOCHA, "k-bocha", base.resolve("/bocha"), base, Duration.ofSeconds(5), false,
                Map.of(), null));
        WebSearchTool.SearchReport bochaReport = bocha.executeDetailed(Map.of("query", "测试", "time_range", "week"));
        assertTrue(bochaReport.ok());
        assertEquals(2, bochaFlakyAttempts.get());
        assertTrue(bochaReport.formattedText().contains("博查命中"));

        // 401 error scrubs API key and marks hardFailure
        ProviderOutcome bochaFail = WebSearchClients.execute(client, mapper,
                new WebSearchConfig(WebSearchProvider.BOCHA, "bocha-super-secret-xyz", base.resolve("/bocha-401"),
                        base, Duration.ofSeconds(5), false, Map.of(), null),
                WebSearchProvider.BOCHA, new SearchRequest("test", 5, "", "", "", "", 1));
        assertTrue(bochaFail.hardFailure());
        assertFalse(bochaFail.error().contains("bocha-super-secret-xyz"));

        // Tavily / Brave / Serper / Exa
        WebSearchTool tavily = new WebSearchTool(client, mapper, new WebSearchConfig(
                WebSearchProvider.TAVILY, "tvly-k", base.resolve("/tavily"), base, Duration.ofSeconds(5), false,
                Map.of(), null));
        assertTrue(tavily.execute(Map.of("query", "spring", "site", "docs.spring.io")).contains("Tavily direct"));

        WebSearchTool brave = new WebSearchTool(client, mapper, new WebSearchConfig(
                WebSearchProvider.BRAVE, "BSA-k", base.resolve("/brave"), base, Duration.ofSeconds(5), false,
                Map.of(), null));
        String braveOut = brave.execute(Map.of("query", "brave", "time_range", "day"));
        assertTrue(braveOut.contains("Brave Hit"));
        assertTrue(braveOut.contains("A & B"));
        assertTrue(braveOut.contains("知识摘要:"));

        WebSearchTool serper = new WebSearchTool(client, mapper, new WebSearchConfig(
                WebSearchProvider.SERPER, "serper-k", base.resolve("/serper/search"), base, Duration.ofSeconds(5),
                false, Map.of(), null));
        String serperOut = serper.execute(Map.of("query", "ai", "category", "news"));
        assertTrue(serperUri.get().endsWith("/serper/news"));
        assertTrue(serperOut.contains("Serper ans"));
        assertTrue(serperOut.contains("News Hit"));

        WebSearchTool exa = new WebSearchTool(client, mapper, new WebSearchConfig(
                WebSearchProvider.EXA, "exa-k", base.resolve("/exa"), base, Duration.ofSeconds(5), false,
                Map.of(), null));
        String exaOut = exa.execute(Map.of("query", "llm", "category", "science", "time_range", "month"));
        assertTrue(exaOut.contains("Exa Paper"));
        assertTrue(exaOut.contains("First highlight"));
    }

    @Test
    void publicSourcesFailoverCooldownAndSupplementalMergeWorkEndToEnd() throws Exception {
        AtomicInteger bochaCalls = new AtomicInteger();
        AtomicReference<String> arxivRawQuery = new AtomicReference<>();
        byte[] stackGzip = gzip("""
                {"items":[{"title":"Fix &amp; Tune Java","link":"https://stackoverflow.com/q/1","answer_count":2,"score":19,"is_answered":true,"tags":["java"],"last_activity_date":1735689600}]}
                """.getBytes(StandardCharsets.UTF_8));

        StubHttpClient client = new StubHttpClient(req -> {
            String path = req.uri().getPath();
            return switch (path) {
                case "/bocha-429" -> {
                    bochaCalls.incrementAndGet();
                    yield StubResponse.of(429, "rate limited");
                }
                case "/tavily-ok" -> okJson("""
                        {"results":[{"title":"Tavily Backup","url":"https://tavily.example/ok","content":"Recovered","score":0.9}]}
                        """);
                case "/search" -> okJson("""
                        {"results":[{"title":"Sparse SearXNG","url":"https://so.example/1","content":"Unrelated","engines":["bing"],"score":1.0}]}
                        """);
                case "/wiki" -> okJson("""
                        {"query":{"search":[{"title":"Java","snippet":"<span>Java</span> language","timestamp":"2026-02-01T00:00:00Z"}]}}
                        """);
                case "/github" -> okJson("""
                        {"items":[{"full_name":"openjdk/httpclient-timeout-demo","html_url":"https://github.com/openjdk/httpclient-timeout-demo","description":"Java HttpClient timeout guide","language":"Java","stargazers_count":20000,"updated_at":"2026-06-01T00:00:00Z"}]}
                        """);
                case "/github-403" -> new StubResponse(403,
                        "{\"message\":\"API rate limit exceeded\"}".getBytes(StandardCharsets.UTF_8),
                        Map.of("X-RateLimit-Remaining", List.of("0")));
                case "/stack" -> new StubResponse(200, stackGzip, Map.of("Content-Encoding", List.of("gzip")));
                case "/arxiv" -> {
                    arxivRawQuery.set(req.uri().getRawQuery());
                    yield StubResponse.of(200, """
                            <?xml version="1.0" encoding="UTF-8"?>
                            <feed xmlns="http://www.w3.org/2005/Atom">
                              <entry>
                                <id>http://arxiv.org/abs/2602.00001v1</id>
                                <published>2026-02-01T00:00:00Z</published>
                                <title>Mixture of Experts</title>
                                <summary>Concise abstract.</summary>
                              </entry>
                            </feed>
                            """);
                }
                case "/hn" -> okJson("""
                        {"hits":[{"title":"Show HN: Pilot","objectID":"42","points":120,"num_comments":30,"created_at":"2026-06-10T10:00:00Z"}]}
                        """);
                case "/openalex" -> okJson("""
                        {"results":[{"display_name":"OpenAlex MoE","primary_location":{"landing_page_url":"https://openalex.example/1","source":{"display_name":"ICML"}},"cited_by_count":64,"publication_date":"2026-03-15"}]}
                        """);
                default -> StubResponse.of(404, "not found");
            };
        });

        URI base = URI.create("http://mock.local");
        PublicSources publicSources = new PublicSources(base.resolve("/wiki"), base.resolve("/wiki"),
                base.resolve("/github"), base.resolve("/stack"), base.resolve("/arxiv"),
                base.resolve("/hn"), base.resolve("/openalex"));

        // 1. Failover from Bocha 429 -> Tavily, second call skips cooling Bocha, bypassCooldown probes directly
        WebSearchConfig failoverCfg = new WebSearchConfig(WebSearchProvider.AUTO, "", null, base,
                Duration.ofSeconds(5), true,
                Map.of(WebSearchProvider.BOCHA, "kb", WebSearchProvider.TAVILY, "kt"),
                publicSources,
                Map.of(WebSearchProvider.BOCHA, base.resolve("/bocha-429"),
                        WebSearchProvider.TAVILY, base.resolve("/tavily-ok")));
        WebSearchTool tool = new WebSearchTool(client, mapper, failoverCfg);
        assertEquals("tavily", tool.executeDetailed(Map.of("query", "backup")).sourceId());
        assertEquals(1, bochaCalls.get());
        WebSearchTool.SearchReport cooled = tool.executeDetailed(Map.of("query", "backup"));
        assertEquals(1, bochaCalls.get());
        assertTrue(cooled.formattedText().contains("冷却中"));
        assertTrue(tool.executeDetailed(Map.of("query", "backup"), true).ok());
        assertEquals(2, bochaCalls.get());

        // 2. Partial SearXNG (<3 hits) supplements with PUBLIC and reranks matching hit first
        WebSearchTool partial = new WebSearchTool(client, mapper, new WebSearchConfig(
                WebSearchProvider.SEARXNG, "", null, base, Duration.ofSeconds(5), true, Map.of(), publicSources));
        WebSearchTool.SearchReport merged = partial.executeDetailed(
                Map.of("query", "Java HttpClient timeout", "category", "it", "count", 5));
        assertEquals("searxng+public", merged.sourceId());
        assertEquals("openjdk/httpclient-timeout-demo", merged.hits().get(0).title());
        assertTrue(merged.formattedText().contains("Fix & Tune Java"));

        // 3. Public science & news & unsupported site warning & GitHub rate-limit diagnosis
        WebSearchTool pub = new WebSearchTool(client, mapper, new WebSearchConfig(
                WebSearchProvider.PUBLIC, "", null, base, Duration.ofSeconds(5), false, Map.of(), publicSources));
        WebSearchTool.SearchReport science = pub.executeDetailed(
                Map.of("query", "Mixture of Experts", "category", "science"));
        assertTrue(science.ok());
        assertTrue(arxivRawQuery.get().contains("all:Mixture+AND+all:of+AND+all:Experts"));
        assertTrue(science.formattedText().contains("OpenAlex MoE"));

        WebSearchTool.SearchReport news = pub.executeDetailed(Map.of("query", "Pilot", "category", "news"));
        assertTrue(news.formattedText().contains("https://news.ycombinator.com/item?id=42"));

        WebSearchTool.SearchReport unsupportedSite = pub.executeDetailed(
                Map.of("query", "test", "site", "unknown-docs.example"));
        assertTrue(unsupportedSite.formattedText().contains("不包含限定站点"));

        PublicSources rateLimitedSources = new PublicSources(base.resolve("/wiki"), base.resolve("/wiki"),
                base.resolve("/github-403"), base.resolve("/stack"), base.resolve("/arxiv"),
                base.resolve("/hn"), base.resolve("/openalex"));
        WebSearchTool rateTool = new WebSearchTool(client, mapper, new WebSearchConfig(
                WebSearchProvider.PUBLIC, "", null, base, Duration.ofSeconds(5), false, Map.of(), rateLimitedSources));
        WebSearchTool.SearchReport rateReport = rateTool.executeDetailed(Map.of("query", "jdk", "site", "github.com"));
        assertFalse(rateReport.ok());
        assertTrue(rateReport.error().contains("每分钟限流"));
    }

    @Test
    void webFetchHandlesRedirectsCharsetGzipNestedHtmlSpaYamlAndDnsRebind() throws Exception {
        String filler = "这是来自 GBK 中文文章正文的核心段落，用来验证嵌套标签提取与编码识别能力。".repeat(6);
        byte[] gbkHtml = ("<html><head><meta charset=\"gbk\"><title>中文 &amp; 指南 &#x2713;</title></head>"
                + "<body><nav><nav>导航噪声</nav></nav><article><p>开头</p><article><p>内嵌引用</p></article><p>"
                + filler + "</p></article><footer>页脚噪声</footer></body></html>").getBytes(Charset.forName("GB18030"));
        byte[] gzipSpa = gzip(("\uFEFF<html><head><title></title><meta property=\"og:title\" content=\"SPA Page\">"
                + "<script>" + "var a=1;".repeat(200) + "</script></head><body><div id=\"app\"></div></body></html>")
                .getBytes(StandardCharsets.UTF_8));

        StubHttpClient client = new StubHttpClient(req -> switch (req.uri().getPath()) {
            case "/start" -> new StubResponse(302, new byte[0], Map.of("Location", List.of("/article")));
            case "/article" -> new StubResponse(200, gbkHtml, Map.of("Content-Type", List.of("text/html")));
            case "/spa" -> new StubResponse(200, gzipSpa,
                    Map.of("Content-Type", List.of("text/html; charset=utf-8"), "Content-Encoding", List.of("gzip")));
            case "/compose.yml" -> new StubResponse(200,
                    "services:\n  api:\n    image: pilot:latest\n".getBytes(StandardCharsets.UTF_8),
                    Map.of("Content-Type", List.of("text/plain; charset=utf-8")));
            case "/loop-a" -> new StubResponse(302, new byte[0], Map.of("Location", List.of("/loop-b")));
            case "/loop-b" -> new StubResponse(302, new byte[0], Map.of("Location", List.of("/loop-a")));
            default -> StubResponse.of(404, "missing");
        });

        WebFetchTool tool = new WebFetchTool(client, uri -> {
        }, Duration.ofSeconds(5));
        String fetched = tool.execute(Map.of("url", "https://example.test/start"));
        assertTrue(fetched.contains("来源: https://example.test/article（由 https://example.test/start 重定向）"));
        assertTrue(fetched.contains("标题: 中文 & 指南 ✓"));
        assertTrue(fetched.contains("开头"));
        assertTrue(fetched.contains("编码识别能力"));
        assertFalse(fetched.contains("导航噪声"));
        assertFalse(fetched.contains("页脚噪声"));
        assertEquals("https://example.test/article", WebFetchTool.parseFetchedSourceUrl(fetched));

        String spa = tool.execute(Map.of("url", "https://example.test/spa"));
        assertTrue(spa.contains("标题: SPA Page"));
        assertTrue(spa.contains("JavaScript 动态渲染"));
        assertFalse(spa.contains("\uFEFF"));

        String yaml = tool.execute(Map.of("url", "https://example.test/compose.yml"));
        assertTrue(yaml.contains("  api:\n    image: pilot:latest"));

        assertTrue(tool.execute(Map.of("url", "https://example.test/loop-a")).contains("重定向循环"));

        // 建连后复核地址失败（DNS 重绑定防护）
        AtomicInteger checks = new AtomicInteger();
        WebFetchTool rebindGuard = new WebFetchTool(client, uri -> {
            if (checks.incrementAndGet() >= 2) {
                throw new IOException("解析到内网地址");
            }
        }, Duration.ofSeconds(5));
        assertTrue(rebindGuard.execute(Map.of("url", "https://example.test/compose.yml"))
                .startsWith("ERROR: 目标地址复核被拒绝"));

        // GZIP 超过解压上限直接抛出 ResponseLimitException
        byte[] compressed = gzip("x".repeat(4096).getBytes(StandardCharsets.UTF_8));
        assertThrows(BoundedHttp.ResponseLimitException.class,
                () -> WebSearchClients.gunzipBounded(compressed, 128));
        assertTrue(WebSearchClients.isConnectionDown(new IOException("wrapped", new ConnectException("refused"))));
        assertEquals("IOException: fail（起因: IllegalStateException: root）",
                WebFetchTool.describeFailure(new IOException("fail", new IllegalStateException("root"))));
    }

    @Test
    void rankerCanonicalizesUrlsMatchesSitesAndTokenizesCjk() {
        assertEquals("https://docs.spring.io/boot?lang=zh",
                WebSearchModels.canonicalUrl("https://DOCS.SPRING.IO:443/boot/?utm_source=a&lang=zh&spm=1#sec"));
        assertTrue(WebSearchModels.matchesSite("https://sub.docs.spring.io/a", "docs.spring.io"));
        assertFalse(WebSearchModels.matchesSite("https://evil-docs.spring.io.example/a", "docs.spring.io"));
        assertTrue(WebSearchModels.extractQueryTokens("Spring Boot 内存泄漏排查指南").contains("spring"));
        assertTrue(WebSearchModels.extractQueryTokens("Spring Boot 内存泄漏排查指南").contains("内存"));

        SearchRequest r1 = new SearchRequest("Java", 5, "tech", "7d", "zh-CN", "site:https://github.com/org", 1);
        SearchRequest r2 = new SearchRequest("Java", 5, "it", "week", "zh", "github.com", 1);
        assertEquals(r1, r2);
        assertEquals("Java site:github.com", r1.effectiveQuery());
        assertTrue(r1.looksTechnical());

        List<SearchHit> ranked = WebSearchModels.deduplicateAndRank(List.of(
                new SearchHit("Noise", "https://example.com/noise", "unrelated", "", List.of("a"), 1.0),
                new SearchHit("Java Guide", "https://example.com/java", "Java tutorial", "", List.of("a"), 0.8),
                new SearchHit("Complete Java Guide", "https://example.com/java?utm_medium=cpc", "Detailed Java tutorial",
                        "2026-01-01", List.of("b"), 0.9)), 5, "Java Guide", "");
        assertEquals(2, ranked.size());
        assertEquals("Complete Java Guide", ranked.get(0).title());
        assertEquals(List.of("a", "b"), ranked.get(0).engines());
    }

    private static StubResponse okJson(String json) {
        return new StubResponse(200, json.getBytes(StandardCharsets.UTF_8),
                Map.of("Content-Type", List.of("application/json")));
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(raw);
        }
        return out.toByteArray();
    }

    private static String readRequestBody(HttpRequest request) {
        Optional<HttpRequest.BodyPublisher> publisher = request.bodyPublisher();
        if (publisher.isEmpty()) {
            return "";
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        publisher.get().subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] bytes = new byte[item.remaining()];
                item.get(bytes);
                out.writeBytes(bytes);
            }

            @Override
            public void onError(Throwable throwable) {
            }

            @Override
            public void onComplete() {
            }
        });
        return out.toString(StandardCharsets.UTF_8);
    }

    private static class StubResponse {

        private final int status;
        private final byte[] body;
        private final Map<String, List<String>> headers;

        StubResponse(int status, byte[] body, Map<String, List<String>> headers) {
            this.status = status;
            this.body = body;
            this.headers = headers;
        }

        static StubResponse of(int status, String body) {
            return new StubResponse(status, body.getBytes(StandardCharsets.UTF_8), Map.of());
        }
    }

    private static class StubHttpClient extends HttpClient {

        private final Function<HttpRequest, StubResponse> handler;

        StubHttpClient(Function<HttpRequest, StubResponse> handler) {
            this.handler = handler;
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> responseBodyHandler) {
            StubResponse stub = handler.apply(request);
            Map<String, List<String>> headerMap = new LinkedHashMap<>(stub.headers);
            HttpHeaders headers = HttpHeaders.of(headerMap, (k, v) -> true);
            @SuppressWarnings("unchecked")
            T body = (T) new ByteArrayInputStream(stub.body);
            HttpResponse<T> response = new HttpResponse<>() {
                @Override
                public int statusCode() {
                    return stub.status;
                }

                @Override
                public HttpRequest request() {
                    return request;
                }

                @Override
                public Optional<HttpResponse<T>> previousResponse() {
                    return Optional.empty();
                }

                @Override
                public HttpHeaders headers() {
                    return headers;
                }

                @Override
                public T body() {
                    return body;
                }

                @Override
                public Optional<SSLSession> sslSession() {
                    return Optional.empty();
                }

                @Override
                public URI uri() {
                    return request.uri();
                }

                @Override
                public Version version() {
                    return Version.HTTP_1_1;
                }
            };
            return CompletableFuture.completedFuture(response);
        }

        @Override
        public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> responseBodyHandler) {
            return sendAsync(request, responseBodyHandler).join();
        }

        @Override
        public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request,
                HttpResponse.BodyHandler<T> responseBodyHandler, HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
            return sendAsync(request, responseBodyHandler);
        }

        @Override
        public Optional<CookieHandler> cookieHandler() {
            return Optional.empty();
        }

        @Override
        public Optional<Duration> connectTimeout() {
            return Optional.empty();
        }

        @Override
        public Redirect followRedirects() {
            return Redirect.NEVER;
        }

        @Override
        public Optional<ProxySelector> proxy() {
            return Optional.empty();
        }

        @Override
        public SSLContext sslContext() {
            return null;
        }

        @Override
        public SSLParameters sslParameters() {
            return new SSLParameters();
        }

        @Override
        public Optional<Authenticator> authenticator() {
            return Optional.empty();
        }

        @Override
        public Version version() {
            return Version.HTTP_1_1;
        }

        @Override
        public Optional<Executor> executor() {
            return Optional.empty();
        }
    }
}
