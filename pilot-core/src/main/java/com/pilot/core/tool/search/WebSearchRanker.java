package com.pilot.core.tool.search;

import com.pilot.core.tool.search.WebSearchModels.SearchHit;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 搜索命中结果去重、URL 规范化、站点过滤与相关性重排协作者
 */
final class WebSearchRanker {

    private static final Set<String> TRACKING_PARAMS = Set.of(
            "spm", "fbclid", "gclid", "msclkid", "yclid", "mc_cid", "mc_eid", "ref_src", "ref_url", "igshid", "si"); // URL 跟踪参数黑名单
    private static final Set<String> STOP_WORDS = Set.of(
            "the", "and", "for", "with", "how", "what", "why", "when", "where", "from", "into", "that", "this",
            "are", "was", "were", "can", "use", "using", "about", "site"); // 英文常见停用词
    private static final Pattern ASCII_TOKEN = Pattern.compile("[a-z0-9][a-z0-9._+-]{1,}"); // ASCII 词项提取模式
    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // 空白折叠模式

    private WebSearchRanker() {
    }

    /**
     * 规范化 URL 去重、严格站点域名过滤、多引擎交叉加权与轻量查询词相关性重排
     */
    static List<SearchHit> deduplicateAndRank(List<SearchHit> rawHits, int limit, String query, String site) {
        if (rawHits == null || rawHits.isEmpty()) {
            return List.of();
        }

        // 先按站点过滤并按规范化 URL 聚合重复命中
        String normalizedSite = site == null ? "" : site.strip().toLowerCase(Locale.ROOT);
        Map<String, MergedHit> merged = new LinkedHashMap<>();
        int index = 0;
        for (SearchHit hit : rawHits) {
            if (hit == null || (hit.title().isEmpty() && hit.url().isEmpty())) {
                continue;
            }
            if (!normalizedSite.isEmpty() && !matchesSite(hit.url(), normalizedSite)) {
                continue;
            }
            String key = hit.url().isEmpty()
                    ? "title:" + hit.title().toLowerCase(Locale.ROOT)
                    : canonicalUrl(hit.url());
            MergedHit existing = merged.get(key);
            if (existing == null) {
                merged.put(key, new MergedHit(hit, index));
            } else {
                existing.merge(hit);
            }
            index++;
        }

        // 结合查询词法匹配、多引擎交叉印证与原始位次先验完成重排
        List<String> tokens = extractQueryTokens(query);
        List<MergedHit> ranked = new ArrayList<>(merged.values());
        ranked.sort(Comparator.comparingDouble((MergedHit item) -> item.effectiveScore(tokens)).reversed()
                .thenComparingInt(item -> item.firstIndex));

        List<SearchHit> result = new ArrayList<>(Math.min(limit, ranked.size()));
        for (MergedHit item : ranked) {
            if (result.size() >= limit) {
                break;
            }
            result.add(item.toHit(tokens));
        }
        return List.copyOf(result);
    }

    /**
     * 判断命中 URL 是否归属于限定站点或其子域名
     */
    static boolean matchesSite(String rawUrl, String site) {
        if (site == null || site.isBlank()) {
            return true;
        }
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }

        // 只按完整主机名或点分隔子域匹配，防 evilgithub.com 这种后缀碰撞绕过 github.com 限制
        try {
            URI uri = URI.create(rawUrl.strip());
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return false;
            }
            String lowerHost = host.toLowerCase(Locale.ROOT);
            String lowerSite = site.strip().toLowerCase(Locale.ROOT);
            return lowerHost.equals(lowerSite) || lowerHost.endsWith("." + lowerSite);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * 从查询串抽取 ASCII 关键词与汉字短词/2-gram，用于轻量相关性打分
     */
    static List<String> extractQueryTokens(String query) {
        if (query == null || query.isBlank()) {
            return List.of();
        }
        LinkedHashSet<String> tokens = new LinkedHashSet<>();

        // 1. 提取英文/数字词项，剔除常见停用词与 site: 语法前缀
        String lower = query.toLowerCase(Locale.ROOT);
        Matcher ascii = ASCII_TOKEN.matcher(lower);
        while (ascii.find()) {
            String token = ascii.group();
            if (!STOP_WORDS.contains(token) && !token.startsWith("site:")) {
                tokens.add(token);
            }
        }

        // 2. 把连续汉字切出来：4 字以内整词保留，更长句子滑窗拆 2-gram（零分词器依赖）
        StringBuilder hanRun = new StringBuilder();
        for (int i = 0; i < query.length(); i++) {
            char ch = query.charAt(i);
            if (Character.UnicodeScript.of(ch) == Character.UnicodeScript.HAN) {
                hanRun.append(ch);
            } else {
                addHanTokens(hanRun, tokens);
            }
        }
        addHanTokens(hanRun, tokens);
        return List.copyOf(tokens);
    }

    /**
     * 规范化 URL：统一小写主机名，移除默认端口、片段、跟踪参数与尾部斜杠
     */
    static String canonicalUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return "";
        }
        String trimmed = rawUrl.strip();
        try {
            // 统一 scheme/host 大小写，剥掉 80/443 默认端口、末尾斜杠与 utm_* 等营销跟踪参数
            URI uri = URI.create(trimmed);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            if (scheme.isEmpty() || host.isEmpty()) {
                return trimmed;
            }
            int port = uri.getPort();
            boolean defaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            while (path.length() > 1 && path.endsWith("/")) {
                path = path.substring(0, path.length() - 1);
            }
            if ("/".equals(path)) {
                path = "";
            }
            String query = filterTrackingQuery(uri.getRawQuery());

            // 按标准形式拼回（天然丢弃 #fragment），让指向同一页面的不同追踪链接能命中同一去重键
            StringBuilder out = new StringBuilder();
            out.append(scheme).append("://").append(host);
            if (port > 0 && !defaultPort) {
                out.append(':').append(port);
            }
            out.append(path);
            if (!query.isEmpty()) {
                out.append('?').append(query);
            }
            return out.toString();
        } catch (IllegalArgumentException e) {
            return trimmed;
        }
    }

    /**
     * 将连续空白折叠为单个空格并去除首尾空白
     */
    static String collapseSpace(String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        return WHITESPACE.matcher(text).replaceAll(" ").strip();
    }

    // 把一段连续汉字转成词项：短词直接收录，长句拆相邻二字词（最多凑到 16 个词防止长问句过重）
    private static void addHanTokens(StringBuilder run, Set<String> out) {
        int len = run.length();
        if (len == 0) {
            return;
        }
        if (len <= 4) {
            out.add(run.toString());
        } else {
            for (int i = 0; i < len - 1 && out.size() < 16; i++) {
                out.add(run.substring(i, i + 2));
            }
        }
        run.setLength(0);
    }

    // 过滤掉 utm_* 和常见广告/埋点追踪参数，保留真正决定页面内容的查询参数
    private static String filterTrackingQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return "";
        }

        // 逐个键值对筛掉营销跟踪参数，保留原顺序避免破坏业务参数语义
        List<String> kept = new ArrayList<>();
        for (String pair : rawQuery.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String name = (eq >= 0 ? pair.substring(0, eq) : pair).toLowerCase(Locale.ROOT);
            if (name.startsWith("utm_") || TRACKING_PARAMS.contains(name)) {
                continue;
            }
            kept.add(pair);
        }
        return String.join("&", kept);
    }

    /**
     * 同一规范化 URL 在多源去重合并过程中的打分聚合态
     */
    private static class MergedHit {

        private final int firstIndex; // 首次出现位次，用于稳定平局排序
        private String title; // 合并后的较完整标题
        private String url; // 合并后的较简洁 URL
        private String snippet; // 合并后的较完整摘要
        private String publishedDate; // 首个非空发布日期
        private final LinkedHashSet<String> engines = new LinkedHashSet<>(); // 命中该条目的引擎集合
        private double baseScore; // 各引擎中最高基础分
        private int duplicates; // 重复命中次数

        private MergedHit(SearchHit hit, int firstIndex) {
            this.firstIndex = firstIndex;
            this.title = hit.title();
            this.url = hit.url();
            this.snippet = hit.snippet();
            this.publishedDate = hit.publishedDate();
            this.engines.addAll(hit.engines());
            this.baseScore = hit.score();
        }

        // 合并同一规范化 URL 的重复命中：留更长标题/摘要、更短干净 URL、合并来源引擎并取最高基础分
        private void merge(SearchHit other) {
            duplicates++;

            // 标题和摘要取信息更完整的版本，URL 反过来取更短（通常追踪参数更少）的版本
            if (other.title().length() > title.length()) {
                title = other.title();
            }
            if (url.isEmpty() || (!other.url().isEmpty() && other.url().length() < url.length())) {
                url = other.url();
            }
            if (other.snippet().length() > snippet.length()) {
                snippet = other.snippet();
            }
            if (publishedDate.isEmpty() && !other.publishedDate().isEmpty()) {
                publishedDate = other.publishedDate();
            }
            engines.addAll(other.engines());
            baseScore = Math.max(baseScore, other.score());
        }

        // 综合基础分、多引擎交叉印证加分、词法匹配分和原始排名先验算出最终排序分
        private double effectiveScore(List<String> tokens) {
            double multiEngineBoost = Math.max(0, engines.size() - 1) * 0.25 + duplicates * 0.35;
            double lexicalBoost = lexicalRelevance(tokens);
            double rankPrior = 0.25 / (1.0 + firstIndex * 0.2);
            return baseScore + multiEngineBoost + lexicalBoost + rankPrior;
        }

        // 计算查询词在标题/URL/摘要里的命中率：标题权重最高，一个词都没沾边则倒扣 0.85 分沉底
        private double lexicalRelevance(List<String> tokens) {
            if (tokens.isEmpty()) {
                return 0.0;
            }

            // 统计每个查询词在标题、链接、摘要三个位置上的覆盖情况
            String lowerTitle = title.toLowerCase(Locale.ROOT);
            String lowerUrl = url.toLowerCase(Locale.ROOT);
            String lowerSnippet = snippet.toLowerCase(Locale.ROOT);
            int titleMatches = 0;
            int urlMatches = 0;
            int snippetMatches = 0;
            int anyMatches = 0;
            for (String token : tokens) {
                boolean inTitle = lowerTitle.contains(token);
                boolean inUrl = lowerUrl.contains(token);
                boolean inSnippet = lowerSnippet.contains(token);
                if (inTitle) {
                    titleMatches++;
                }
                if (inUrl) {
                    urlMatches++;
                }
                if (inSnippet) {
                    snippetMatches++;
                }
                if (inTitle || inUrl || inSnippet) {
                    anyMatches++;
                }
            }

            // 完全不沾边的噪声结果给明显负分，压到真正相关条目后面
            if (anyMatches == 0) {
                return -0.85;
            }
            double total = tokens.size();
            return 1.2 * (titleMatches / total) + 0.5 * (urlMatches / total) + 0.6 * (snippetMatches / total);
        }

        private SearchHit toHit(List<String> tokens) {
            return new SearchHit(title, url, snippet, publishedDate, List.copyOf(engines), effectiveScore(tokens));
        }
    }
}
