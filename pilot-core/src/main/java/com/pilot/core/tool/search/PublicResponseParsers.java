package com.pilot.core.tool.search;

import com.pilot.core.tool.search.WebSearchModels.SearchHit;
import com.pilot.kit.util.Copies;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 免密钥官方公开只读 API 响应解析器（Wikipedia / GitHub / StackExchange / arXiv / HackerNews / OpenAlex）
 */
final class PublicResponseParsers {

    private static final Pattern WHITESPACE = Pattern.compile("\\s+"); // arXiv 分词空白模式
    private static final Pattern ARXIV_STRIP_CHARS = Pattern.compile("[\"'()\\[\\]:]+"); // arXiv 特殊语法符号清理模式

    private PublicResponseParsers() {
    }

    /**
     * 将自然语言查询词拆分为 arXiv {@code all:term+AND+...} 检索表达式
     */
    static String buildArxivQuery(String query) {
        String cleaned = query == null ? "" : query.strip();
        if (cleaned.isEmpty()) {
            return "all:";
        }

        // 按空白分词并剥掉引号/括号/冒号等 arXiv 语法保留字，最多拼 6 个词免得表达式过长无结果
        String[] parts = WHITESPACE.split(cleaned);
        List<String> terms = new ArrayList<>();
        for (String part : parts) {
            String token = ARXIV_STRIP_CHARS.matcher(part).replaceAll("").strip();
            if (token.isEmpty()) continue;
            terms.add("all:" + WebSearchHttpSupport.encode(token));
            if (terms.size() >= 6) break;
        }
        if (terms.isEmpty()) {
            return "all:" + WebSearchHttpSupport.encode(cleaned);
        }
        return String.join("+AND+", terms);
    }

    // 解析 Wikipedia 搜索 API 响应，把条目标题拼成对应语言版本的百科词条链接
    static List<SearchHit> parseWikipedia(ObjectMapper mapper, String body, String lang, String source,
            double baseScore) {
        JsonNode list = mapper.readTree(body).path("query").path("search");
        List<SearchHit> hits = new ArrayList<>();
        int idx = 0;

        // 逐条清洗 HTML 高亮标签，空格转下划线再做 URL 编码拼出标准词条地址
        for (JsonNode item : list) {
            String title = WebSearchHttpSupport.cleanText(item.path("title").asString(""));
            if (title.isEmpty()) {
                continue;
            }
            String pageUrl = "https://" + lang + ".wikipedia.org/wiki/"
                    + WebSearchHttpSupport.encode(title.replace(' ', '_')).replace("+", "%20");
            String snippet = WebSearchHttpSupport.truncate(
                    WebSearchHttpSupport.cleanText(item.path("snippet").asString("")),
                    WebSearchHttpSupport.MAX_SNIPPET_CHARS);
            String timestamp = WebSearchHttpSupport.normalizeDate(item.path("timestamp").asString(""));
            hits.add(new SearchHit(title, pageUrl, snippet, timestamp, List.of(source),
                    Math.max(0.1, baseScore - idx * 0.03)));
            idx++;
        }
        return hits;
    }

    // 解析 GitHub 仓库搜索响应，把主语言、Star 数与简介拼进摘要
    static List<SearchHit> parseGitHub(ObjectMapper mapper, String body, String source, double baseScore) {
        JsonNode items = mapper.readTree(body).path("items");
        List<SearchHit> hits = new ArrayList<>();
        int idx = 0;

        // 逐条抽出仓库名、地址和元信息，按结果名次略微递减基础分
        for (JsonNode item : items) {
            String title = WebSearchHttpSupport.cleanText(item.path("full_name").asString(""));
            String hitUrl = item.path("html_url").asString("").strip();
            if (title.isEmpty() && hitUrl.isEmpty()) continue;
            String desc = WebSearchHttpSupport.cleanText(item.path("description").asString(""));
            String lang = WebSearchHttpSupport.cleanText(item.path("language").asString(""));
            long stars = item.path("stargazers_count").asLong(0L);
            String snippet = formatGitHubSnippet(lang, stars, desc);
            String updated = WebSearchHttpSupport.normalizeDate(item.path("updated_at").asString(""));
            hits.add(new SearchHit(title, hitUrl,
                    WebSearchHttpSupport.truncate(snippet.strip(), WebSearchHttpSupport.MAX_SNIPPET_CHARS),
                    updated, List.of(source), Math.max(0.1, baseScore - idx * 0.03)));
            idx++;
        }
        return hits;
    }

    // 把仓库主语言和 Star 数拼成前缀标签（如 [Java · ★1200]）
    private static String formatGitHubSnippet(String lang, long stars, String desc) {
        if (lang.isEmpty() && stars <= 0) return desc;
        StringBuilder meta = new StringBuilder("[");
        if (!lang.isEmpty()) meta.append(lang);
        if (stars > 0) meta.append(lang.isEmpty() ? "" : " · ").append('★').append(stars);
        return meta.append("] ").append(desc).toString();
    }

    // 解析 StackOverflow 问答结果：汇总是否已采纳、回答数、得分和前 4 个标签作为摘要
    static List<SearchHit> parseStackExchange(ObjectMapper mapper, String body, String source, double baseScore) {
        JsonNode items = mapper.readTree(body).path("items");
        List<SearchHit> hits = new ArrayList<>();
        int idx = 0;

        // 逐条提取问题标题、链接和互动状态，把秒级时间戳转成 UTC 日期
        for (JsonNode item : items) {
            String title = WebSearchHttpSupport.cleanText(item.path("title").asString(""));
            String hitUrl = item.path("link").asString("").strip();
            int answers = item.path("answer_count").asInt(0);
            int score = item.path("score").asInt(0);
            boolean answered = item.path("is_answered").asBoolean(false);
            List<String> tags = readTopTags(item.path("tags"), 4);
            StringBuilder snippet = new StringBuilder();
            snippet.append(answered ? "已解答" : "未采纳")
                    .append(" · 回答 ").append(answers)
                    .append(" · 得分 ").append(score);
            if (!tags.isEmpty()) {
                snippet.append(" · 标签: ").append(String.join(", ", tags));
            }
            long epoch = item.path("last_activity_date").asLong(0L);
            String date = epoch > 0
                    ? LocalDate.ofInstant(Instant.ofEpochSecond(epoch), ZoneOffset.UTC).toString()
                    : "";
            if (!title.isEmpty() || !hitUrl.isEmpty()) {
                hits.add(new SearchHit(title, hitUrl, snippet.toString(), date, List.of(source),
                        Math.max(0.1, baseScore - idx * 0.03)));
                idx++;
            }
        }
        return hits;
    }

    // 读取问答条目里前 limit 个非空标签
    private static List<String> readTopTags(JsonNode tagsNode, int limit) {
        List<String> tags = new ArrayList<>();
        for (JsonNode tag : tagsNode) {
            String value = tag.asString("").strip();
            if (value.isEmpty()) continue;
            tags.add(value);
            if (tags.size() >= limit) break;
        }
        return tags;
    }

    // 解析 arXiv Atom XML 论文列表，先关死 XXE/DOCTYPE 再逐条抽标题、摘要和发布日期
    static List<SearchHit> parseArxiv(String body, String source, int limit, double baseScore) throws Exception {
        // 禁用外部实体与 DOCTYPE，防止 Atom XML 解析触发 XXE
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);

        Document doc = factory.newDocumentBuilder()
                .parse(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
        NodeList entries = doc.getElementsByTagName("entry");
        List<SearchHit> hits = new ArrayList<>();
        for (int i = 0; i < entries.getLength() && hits.size() < limit; i++) {
            Node node = entries.item(i);
            if (!(node instanceof Element entry)) {
                continue;
            }
            String title = WebSearchHttpSupport.cleanText(childText(entry, "title"));
            String idUrl = childText(entry, "id").strip();
            String summary = WebSearchHttpSupport.truncate(
                    WebSearchHttpSupport.cleanText(childText(entry, "summary")),
                    WebSearchHttpSupport.MAX_SNIPPET_CHARS);
            String published = WebSearchHttpSupport.normalizeDate(childText(entry, "published"));
            if (!title.isEmpty() || !idUrl.isEmpty()) {
                hits.add(new SearchHit(title, idUrl, summary, published, List.of(source),
                        Math.max(0.1, baseScore - i * 0.03)));
            }
        }
        return hits;
    }

    // 解析 Hacker News Algolia 响应：纯讨论帖没有外链时自动补上 HN 帖子页链接
    static List<SearchHit> parseHackerNews(ObjectMapper mapper, String body, String source, double baseScore) {
        JsonNode items = mapper.readTree(body).path("hits");
        List<SearchHit> hits = new ArrayList<>();
        int idx = 0;

        // 逐条组装赞同数、评论数与链接，优先跳外链，Ask HN 等无外链帖则指向原讨论页
        for (JsonNode item : items) {
            String title = WebSearchHttpSupport.cleanText(item.path("title").asString(""));
            String objectId = item.path("objectID").asString("").strip();
            String hitUrl = Copies.firstNonBlank(item.path("url").asString(""),
                    objectId.isEmpty() ? "" : "https://news.ycombinator.com/item?id=" + objectId);
            int points = item.path("points").asInt(0);
            int comments = item.path("num_comments").asInt(0);
            String snippet = "Hacker News · 赞同 " + points + " · 评论 " + comments;
            String date = WebSearchHttpSupport.normalizeDate(item.path("created_at").asString(""));
            if (!title.isEmpty() || !hitUrl.isEmpty()) {
                hits.add(new SearchHit(title, hitUrl, snippet, date, List.of(source),
                        Math.max(0.1, baseScore - idx * 0.03)));
                idx++;
            }
        }
        return hits;
    }

    // 解析 OpenAlex 学术文献响应：链接按着陆页 -> DOI -> OpenAlex ID 顺次兜底，摘要附期刊名与被引数
    static List<SearchHit> parseOpenAlex(ObjectMapper mapper, String body, String source, double baseScore) {
        JsonNode items = mapper.readTree(body).path("results");
        List<SearchHit> hits = new ArrayList<>();
        int idx = 0;

        // 逐条抽出论文名、可用链接、发表载体与被引次数
        for (JsonNode item : items) {
            String title = WebSearchHttpSupport.cleanText(Copies.firstNonBlank(
                    item.path("display_name").asString(""), item.path("title").asString("")));
            String hitUrl = Copies.firstNonBlank(
                    item.path("primary_location").path("landing_page_url").asString(""),
                    item.path("doi").asString(""),
                    item.path("id").asString(""));
            int cited = item.path("cited_by_count").asInt(0);
            String venue = WebSearchHttpSupport.cleanText(
                    item.path("primary_location").path("source").path("display_name").asString(""));
            StringBuilder snippet = new StringBuilder();
            if (!venue.isEmpty()) {
                snippet.append(venue).append(" · ");
            }
            snippet.append("被引 ").append(cited);
            String date = WebSearchHttpSupport.normalizeDate(Copies.firstNonBlank(
                    item.path("publication_date").asString(""), item.path("publication_year").asString("")));
            if (!title.isEmpty() || !hitUrl.isEmpty()) {
                hits.add(new SearchHit(title, hitUrl, snippet.toString(), date, List.of(source),
                        Math.max(0.1, baseScore - idx * 0.03)));
                idx++;
            }
        }
        return hits;
    }

    // 读取 XML 元素下首个同名子标签的文本内容，缺失时返回空串
    private static String childText(Element parent, String tag) {
        NodeList list = parent.getElementsByTagName(tag);
        if (list.getLength() == 0) {
            return "";
        }
        String text = list.item(0).getTextContent();
        return text == null ? "" : text;
    }
}
