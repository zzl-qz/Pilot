package com.pilot.core.tool.search;

import com.pilot.kit.util.Copies;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * 联网搜索请求、命中条目与来源执行结果模型
 */
public final class WebSearchModels {

    public static final int DEFAULT_COUNT = 8; // 默认返回命中条数
    public static final int MAX_COUNT = 15; // 单次最大返回命中条数
    public static final int MAX_PAGE = 5; // 允许翻页的最大页码

    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // 站点域名空白清理模式
    private static final List<String> TECHNICAL_KEYWORDS = List.of(
            "java", "python", "typescript", "javascript", "rust", "golang", "spring", "react", "docker",
            "kubernetes", "git", "linux", "macos", "windows", "api", "sdk", "cli", "error", "exception",
            "stacktrace", "github", "npm", "maven", "gradle", "sql", "http", "ssl", "tls"); // 技术检索判定关键词

    private WebSearchModels() {
    }

    /**
     * 归一化后的单次联网检索请求参数
     */
    @Getter
    @EqualsAndHashCode
    public static class SearchRequest {

        private final String query; // 原始搜索关键词
        private final int count; // 目标返回条数（1..15）
        private final String category; // 归一化搜索分类（general/news/it/science）
        private final String timeRange; // 归一化时间范围（day/week/month/year 或空）
        private final String language; // 归一化语言偏好（zh/en/all 或空）
        private final String site; // 归一化限定站点域名
        private final int page; // 归一化页码（1..5）

        public SearchRequest(String query, int count, String category, String timeRange, String language, String site,
                int page) {
            this.query = query == null ? "" : query.strip();
            this.count = Math.max(1, Math.min(MAX_COUNT, count <= 0 ? DEFAULT_COUNT : count));
            this.category = normalizeCategory(category);
            this.timeRange = normalizeTimeRange(timeRange);
            this.language = normalizeLanguage(language);
            this.site = normalizeSite(site);
            this.page = Math.max(1, Math.min(MAX_PAGE, page <= 0 ? 1 : page));
        }

        public String query() {
            return query;
        }

        public int count() {
            return count;
        }

        public String category() {
            return category;
        }

        public String timeRange() {
            return timeRange;
        }

        public String language() {
            return language;
        }

        public String site() {
            return site;
        }

        public int page() {
            return page;
        }

        /**
         * 构造附带 {@code site:} 限定的最终查询词
         */
        public String effectiveQuery() {
            if (site.isEmpty()) {
                return query;
            }
            if (query.toLowerCase(Locale.ROOT).contains("site:")) {
                return query;
            }
            return query + " site:" + site;
        }

        // 判断关键词中是否含汉字，供公开源在未指定语言时决定优先查中文维基还是英文维基
        public boolean containsCjk() {
            for (int i = 0; i < query.length(); i++) {
                Character.UnicodeScript script = Character.UnicodeScript.of(query.charAt(i));
                if (script == Character.UnicodeScript.HAN) {
                    return true;
                }
            }
            return false;
        }

        // 判断请求是否偏编程/运维技术主题，用于英文兜底搜索时自动补查 StackOverflow 和 HN
        public boolean looksTechnical() {
            if ("it".equals(category)) {
                return true;
            }
            String lower = query.toLowerCase(Locale.ROOT);
            for (String token : TECHNICAL_KEYWORDS) {
                if (lower.contains(token)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public String toString() {
            return "SearchRequest[query=" + query + ", count=" + count + ", category=" + category
                    + ", timeRange=" + timeRange + ", language=" + language + ", site=" + site
                    + ", page=" + page + "]";
        }

        // 把别名（tech/code/academic/paper 等）归一为四种标准搜索分类
        private static String normalizeCategory(String raw) {
            if (raw == null || raw.isBlank()) {
                return "general";
            }
            String value = raw.strip().toLowerCase(Locale.ROOT);
            return switch (value) {
                case "news", "it", "science", "general" -> value;
                case "tech", "code", "dev" -> "it";
                case "academic", "paper", "papers" -> "science";
                default -> "general";
            };
        }

        // 把 1d/7d/past_month 等常见时间写法归一为 day/week/month/year
        private static String normalizeTimeRange(String raw) {
            if (raw == null || raw.isBlank()) {
                return "";
            }
            String value = raw.strip().toLowerCase(Locale.ROOT);
            return switch (value) {
                case "day", "1d", "24h", "today", "past_day", "oneday" -> "day";
                case "week", "7d", "past_week", "oneweek" -> "week";
                case "month", "30d", "past_month", "onemonth" -> "month";
                case "year", "365d", "past_year", "oneyear" -> "year";
                default -> "";
            };
        }

        // 把 zh-CN/en-US/auto 等写法归一为 zh/en/all，无法识别时退回空串不加语言限制
        private static String normalizeLanguage(String raw) {
            if (raw == null || raw.isBlank()) {
                return "";
            }
            // 按前缀匹配中英文变体，auto 等价于 all
            String value = raw.strip().toLowerCase(Locale.ROOT);
            if (value.startsWith("zh")) {
                return "zh";
            }
            if (value.startsWith("en")) {
                return "en";
            }
            if ("all".equals(value) || "auto".equals(value)) {
                return "all";
            }
            return "";
        }

        // 把用户传入的完整 URL 或 "site:xxx" 清洗成纯小写域名（去掉路径、空白和前导点）
        private static String normalizeSite(String raw) {
            if (raw == null || raw.isBlank()) {
                return "";
            }

            // 兼容模型把 "site:github.com" 或 "https://docs.spring.io/..." 整段塞进 site 参数
            String text = raw.strip();
            if (text.toLowerCase(Locale.ROOT).startsWith("site:")) {
                text = text.substring(5).strip();
            }
            text = extractUrlHost(text);
            int slash = text.indexOf('/');
            if (slash > 0) text = text.substring(0, slash);
            text = WHITESPACE.matcher(text).replaceAll("").toLowerCase(Locale.ROOT);
            while (text.startsWith(".")) {
                text = text.substring(1);
            }
            return text;
        }

        // 如果带协议头就按 URI 抠出主机名，解析失败时原样交回外层按斜杠截断
        private static String extractUrlHost(String text) {
            if (!text.contains("://")) return text;
            try {
                URI parsed = URI.create(text);
                return parsed.getHost() != null && !parsed.getHost().isBlank() ? parsed.getHost() : text;
            } catch (IllegalArgumentException ignored) {
                // 非标准 URL 保留原始文本继续按域名段清理
                return text;
            }
        }
    }

    /**
     * 单条搜索命中结果（跨包对外暴露并直接用于 JSON 响应序列化）
     */
    public record SearchHit(String title, String url, String snippet, String publishedDate, List<String> engines,
            double score) {

        public SearchHit {
            title = title == null ? "" : collapseSpace(title);
            url = url == null ? "" : url.strip();
            snippet = snippet == null ? "" : collapseSpace(snippet);
            publishedDate = publishedDate == null ? "" : publishedDate.strip();
            engines = engines == null ? List.of() : List.copyOf(new LinkedHashSet<>(engines));
        }
    }

    /**
     * 单个搜索提供商的执行结果（含命中条目、直接回答、诊断提示与失败分类）
     */
    @Getter
    @EqualsAndHashCode
    public static class ProviderOutcome {

        private final String sourceId; // 提供商标识
        private final String sourceLabel; // 提供商展示名称
        private final List<SearchHit> hits; // 排序去重后的命中结果
        private final List<String> answers; // 直接回答摘要列表
        private final List<String> infoboxes; // 知识卡片摘要列表
        private final List<String> suggestions; // 相关搜索建议列表
        private final List<String> warnings; // 诊断与降级提示
        private final String error; // 失败原因（正常响应为 null）
        private final boolean down; // 是否因目标连接不可达失败
        private final boolean timeout; // 是否因请求超时失败
        private final boolean hardFailure; // 是否触发短时熔断冷却的硬失败

        public ProviderOutcome(String sourceId, String sourceLabel, List<SearchHit> hits, List<String> answers,
                List<String> infoboxes, List<String> suggestions, List<String> warnings, String error, boolean down,
                boolean timeout) {
            this(sourceId, sourceLabel, hits, answers, infoboxes, suggestions, warnings, error, down, timeout, down);
        }

        public ProviderOutcome(String sourceId, String sourceLabel, List<SearchHit> hits, List<String> answers,
                List<String> infoboxes, List<String> suggestions, List<String> warnings, String error, boolean down,
                boolean timeout, boolean hardFailure) {
            this.sourceId = sourceId;
            this.sourceLabel = sourceLabel;
            this.hits = Copies.list(hits);
            this.answers = Copies.list(answers);
            this.infoboxes = Copies.list(infoboxes);
            this.suggestions = Copies.list(suggestions);
            this.warnings = Copies.list(warnings);
            this.error = error;
            this.down = down;
            this.timeout = timeout;
            this.hardFailure = hardFailure;
        }

        public String sourceId() {
            return sourceId;
        }

        public String sourceLabel() {
            return sourceLabel;
        }

        public List<SearchHit> hits() {
            return hits;
        }

        public List<String> answers() {
            return answers;
        }

        public List<String> infoboxes() {
            return infoboxes;
        }

        public List<String> suggestions() {
            return suggestions;
        }

        public List<String> warnings() {
            return warnings;
        }

        public String error() {
            return error;
        }

        public boolean down() {
            return down;
        }

        public boolean timeout() {
            return timeout;
        }

        public boolean hardFailure() {
            return hardFailure;
        }

        public boolean hasContent() {
            return !hits.isEmpty() || !answers.isEmpty() || !infoboxes.isEmpty();
        }

        public static ProviderOutcome failure(String sourceId, String sourceLabel, String error, boolean down,
                boolean timeout) {
            return new ProviderOutcome(sourceId, sourceLabel, List.of(), List.of(), List.of(), List.of(), List.of(),
                    error, down, timeout, down);
        }

        public static ProviderOutcome hardFailure(String sourceId, String sourceLabel, String error) {
            return new ProviderOutcome(sourceId, sourceLabel, List.of(), List.of(), List.of(), List.of(), List.of(),
                    error, false, false, true);
        }

        @Override
        public String toString() {
            return "ProviderOutcome[sourceId=" + sourceId + ", sourceLabel=" + sourceLabel
                    + ", hits=" + hits.size() + ", error=" + error + ", down=" + down
                    + ", timeout=" + timeout + ", hardFailure=" + hardFailure + "]";
        }
    }

    public static List<SearchHit> deduplicateAndRank(List<SearchHit> rawHits, int limit) {
        return WebSearchRanker.deduplicateAndRank(rawHits, limit, "", "");
    }

    public static List<SearchHit> deduplicateAndRank(List<SearchHit> rawHits, int limit, String query, String site) {
        return WebSearchRanker.deduplicateAndRank(rawHits, limit, query, site);
    }

    public static boolean matchesSite(String rawUrl, String site) {
        return WebSearchRanker.matchesSite(rawUrl, site);
    }

    static List<String> extractQueryTokens(String query) {
        return WebSearchRanker.extractQueryTokens(query);
    }

    public static String canonicalUrl(String rawUrl) {
        return WebSearchRanker.canonicalUrl(rawUrl);
    }

    public static String collapseSpace(String text) {
        return WebSearchRanker.collapseSpace(text);
    }
}
