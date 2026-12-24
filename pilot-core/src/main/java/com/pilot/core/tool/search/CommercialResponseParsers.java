package com.pilot.core.tool.search;

import com.pilot.core.tool.search.WebSearchModels.SearchHit;
import com.pilot.kit.util.Copies;
import lombok.Getter;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 商用搜索 API 响应 JSON 解析器（博查 / Tavily / Brave / Serper / Exa）
 */
final class CommercialResponseParsers {

    private CommercialResponseParsers() {
    }

    // 解析博查响应：兼容 data.webPages 与顶层 webPages 两种返回结构，按位次递减打分
    static ParsedResults parseBocha(JsonNode root) {
        // 博查不同版本接口可能包一层 data，先取 data.webPages，没有再退回顶层
        JsonNode values = root.path("data").path("webPages").path("value");
        if (!values.isArray()) {
            values = root.path("webPages").path("value");
        }

        // 逐条抽出标题、链接、摘要和发布时间，用名次折算一个基础分供后续重排
        List<SearchHit> hits = new ArrayList<>();
        int idx = 0;
        for (JsonNode item : values) {
            String title = WebSearchHttpSupport.cleanText(item.path("name").asString(""));
            String hitUrl = item.path("url").asString("").strip();
            String snippet = WebSearchHttpSupport.truncate(
                    WebSearchHttpSupport.cleanText(Copies.firstNonBlank(
                            item.path("summary").asString(""), item.path("snippet").asString(""))),
                    WebSearchHttpSupport.MAX_SNIPPET_CHARS);
            String published = Copies.firstNonBlank(
                    item.path("datePublished").asString(""), item.path("dateLastCrawled").asString(""));
            if (!title.isEmpty() || !hitUrl.isEmpty()) {
                hits.add(new SearchHit(title, hitUrl, snippet, WebSearchHttpSupport.normalizeDate(published),
                        List.of("bocha"), Math.max(0.1, 1.0 - idx * 0.02)));
                idx++;
            }
        }
        return ParsedResults.hitsOnly(hits);
    }

    // 解析 Tavily 响应：同时提取顶层直答（answer）和带相关性打分的网页结果列表
    static ParsedResults parseTavily(JsonNode root) {
        // 顶层 answer 是 Tavily 聚合好的直答摘要，允许比单条 snippet 宽一倍
        List<String> answers = new ArrayList<>();
        String answer = WebSearchHttpSupport.truncate(
                WebSearchHttpSupport.cleanText(root.path("answer").asString("")),
                WebSearchHttpSupport.MAX_SNIPPET_CHARS * 2);
        if (!answer.isEmpty()) {
            answers.add(answer);
        }

        // 提取网页结果，沿用 Tavily 自带的相关性分数（缺省按 0.5 兜底）
        List<SearchHit> hits = new ArrayList<>();
        for (JsonNode item : root.path("results")) {
            String title = WebSearchHttpSupport.cleanText(item.path("title").asString(""));
            String hitUrl = item.path("url").asString("").strip();
            String snippet = WebSearchHttpSupport.truncate(
                    WebSearchHttpSupport.cleanText(item.path("content").asString("")),
                    WebSearchHttpSupport.MAX_SNIPPET_CHARS);
            String published = item.path("published_date").asString("");
            double score = item.path("score").isNumber() ? item.path("score").asDouble(0.5) : 0.5;
            if (!title.isEmpty() || !hitUrl.isEmpty()) {
                hits.add(new SearchHit(title, hitUrl, snippet, WebSearchHttpSupport.normalizeDate(published),
                        List.of("tavily"), score));
            }
        }
        return new ParsedResults(hits, answers, List.of(), List.of());
    }

    // 解析 Brave 响应：分别抽出 web.results 网页列表和 infobox 知识卡片
    static ParsedResults parseBrave(JsonNode root) {
        // 1. 解析网页结果列表
        List<SearchHit> hits = new ArrayList<>();
        int idx = 0;
        for (JsonNode item : root.path("web").path("results")) {
            String title = WebSearchHttpSupport.cleanText(item.path("title").asString(""));
            String hitUrl = item.path("url").asString("").strip();
            String snippet = WebSearchHttpSupport.truncate(
                    WebSearchHttpSupport.cleanText(item.path("description").asString("")),
                    WebSearchHttpSupport.MAX_SNIPPET_CHARS);
            String published = Copies.firstNonBlank(
                    item.path("page_age").asString(""), item.path("age").asString(""));
            if (!title.isEmpty() || !hitUrl.isEmpty()) {
                hits.add(new SearchHit(title, hitUrl, snippet, WebSearchHttpSupport.normalizeDate(published),
                        List.of("brave-api"), Math.max(0.1, 1.0 - idx * 0.02)));
                idx++;
            }
        }

        // 2. 提取知识卡片摘要，方便主格式器置顶展示事实速览
        List<String> infoboxes = new ArrayList<>();
        for (JsonNode item : root.path("infobox").path("results")) {
            String formatted = WebSearchHttpSupport.formatInfobox(
                    WebSearchHttpSupport.cleanText(item.path("title").asString("")),
                    WebSearchHttpSupport.truncate(
                            WebSearchHttpSupport.cleanText(item.path("description").asString("")),
                            WebSearchHttpSupport.MAX_SNIPPET_CHARS),
                    "");
            if (!formatted.isEmpty()) {
                infoboxes.add(formatted);
            }
        }
        return new ParsedResults(hits, List.of(), infoboxes, List.of());
    }

    // 解析 Serper（Google 代理）响应：汇集直答框、知识图谱、有机/新闻结果与最多 5 条相关搜索
    static ParsedResults parseSerper(JsonNode root) {
        List<String> answers = new ArrayList<>();
        appendSerperAnswerBox(root.path("answerBox"), answers);
        List<String> infoboxes = new ArrayList<>();
        appendSerperKnowledgeGraph(root.path("knowledgeGraph"), infoboxes);

        // organic 为空时回落读取 news 结果列表
        JsonNode list = root.path("organic");
        if (!list.isArray() || list.isEmpty()) {
            list = root.path("news");
        }
        List<SearchHit> hits = new ArrayList<>();
        int idx = 0;
        for (JsonNode item : list) {
            String title = WebSearchHttpSupport.cleanText(item.path("title").asString(""));
            String hitUrl = item.path("link").asString("").strip();
            String snippet = WebSearchHttpSupport.truncate(
                    WebSearchHttpSupport.cleanText(item.path("snippet").asString("")),
                    WebSearchHttpSupport.MAX_SNIPPET_CHARS);
            String published = item.path("date").asString("");
            if (!title.isEmpty() || !hitUrl.isEmpty()) {
                hits.add(new SearchHit(title, hitUrl, snippet, WebSearchHttpSupport.normalizeDate(published),
                        List.of("serper"), Math.max(0.1, 1.0 - idx * 0.02)));
                idx++;
            }
        }
        List<String> suggestions = new ArrayList<>();
        for (JsonNode related : root.path("relatedSearches")) {
            String q = WebSearchHttpSupport.cleanText(related.path("query").asString(""));
            if (!q.isEmpty() && suggestions.size() < 5) {
                suggestions.add(q);
            }
        }
        return new ParsedResults(hits, answers, infoboxes, suggestions);
    }

    // 提取 Serper 的 answerBox 直答（优先 answer 字段，缺省退回 snippet）
    private static void appendSerperAnswerBox(JsonNode answerBox, List<String> answers) {
        if (!answerBox.isObject()) return;
        String ans = Copies.firstNonBlank(
                answerBox.path("answer").asString(""), answerBox.path("snippet").asString(""));
        if (ans.isEmpty()) return;
        answers.add(WebSearchHttpSupport.truncate(
                WebSearchHttpSupport.cleanText(ans), WebSearchHttpSupport.MAX_SNIPPET_CHARS));
    }

    // 提取 Serper 的 knowledgeGraph 知识图谱卡片
    private static void appendSerperKnowledgeGraph(JsonNode kg, List<String> infoboxes) {
        if (!kg.isObject()) return;
        String formatted = WebSearchHttpSupport.formatInfobox(
                WebSearchHttpSupport.cleanText(kg.path("title").asString("")),
                WebSearchHttpSupport.truncate(
                        WebSearchHttpSupport.cleanText(kg.path("description").asString("")),
                        WebSearchHttpSupport.MAX_SNIPPET_CHARS),
                "");
        if (!formatted.isEmpty()) infoboxes.add(formatted);
    }

    // 解析 Exa 语义搜索响应：摘要按 text -> summary -> 首条 highlight 顺次兜底
    static ParsedResults parseExa(JsonNode root) {
        List<SearchHit> hits = new ArrayList<>();

        // 逐条提取语义命中并保留 Exa 原生相关性得分
        for (JsonNode item : root.path("results")) {
            String title = WebSearchHttpSupport.cleanText(item.path("title").asString(""));
            String hitUrl = item.path("url").asString("").strip();
            String firstHighlight = item.path("highlights").isArray() && !item.path("highlights").isEmpty()
                    ? item.path("highlights").get(0).asString("")
                    : "";
            String snippet = WebSearchHttpSupport.truncate(
                    WebSearchHttpSupport.cleanText(Copies.firstNonBlank(
                            item.path("text").asString(""), item.path("summary").asString(""), firstHighlight)),
                    WebSearchHttpSupport.MAX_SNIPPET_CHARS);
            String published = item.path("publishedDate").asString("");
            double score = item.path("score").isNumber() ? item.path("score").asDouble(0.5) : 0.5;
            if (!title.isEmpty() || !hitUrl.isEmpty()) {
                hits.add(new SearchHit(title, hitUrl, snippet, WebSearchHttpSupport.normalizeDate(published),
                        List.of("exa"), score));
            }
        }
        return ParsedResults.hitsOnly(hits);
    }

    /**
     * 商用 API 响应解析后的中间聚合结果
     */
    @Getter
    static class ParsedResults {

        private final List<SearchHit> hits; // 原始命中列表
        private final List<String> answers; // 直接回答列表
        private final List<String> infoboxes; // 知识卡片摘要列表
        private final List<String> suggestions; // 相关搜索建议

        ParsedResults(List<SearchHit> hits, List<String> answers, List<String> infoboxes, List<String> suggestions) {
            this.hits = hits;
            this.answers = answers;
            this.infoboxes = infoboxes;
            this.suggestions = suggestions;
        }

        static ParsedResults hitsOnly(List<SearchHit> hits) {
            return new ParsedResults(hits, List.of(), List.of(), List.of());
        }
    }
}
