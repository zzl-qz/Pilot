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
        String[] parts = WHITESPACE.split(cleaned);
        List<String> terms = new ArrayList<>();
        for (String part : parts) {
            String token = ARXIV_STRIP_CHARS.matcher(part).replaceAll("").strip();
            if (!token.isEmpty()) {
                terms.add("all:" + WebSearchHttpSupport.encode(token));
                if (terms.size() >= 6) {
                    break;
                }
            }
        }
        if (terms.isEmpty()) {
            return "all:" + WebSearchHttpSupport.encode(cleaned);
        }
        return String.join("+AND+", terms);
    }

    static List<SearchHit> parseWikipedia(ObjectMapper mapper, String body, String lang, String source,
            double baseScore) {
        JsonNode list = mapper.readTree(body).path("query").path("search");
        List<SearchHit> hits = new ArrayList<>();
        int idx = 0;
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

    static List<SearchHit> parseGitHub(ObjectMapper mapper, String body, String source, double baseScore) {
        JsonNode items = mapper.readTree(body).path("items");
        List<SearchHit> hits = new ArrayList<>();
        int idx = 0;
        for (JsonNode item : items) {
            String title = WebSearchHttpSupport.cleanText(item.path("full_name").asString(""));
            String hitUrl = item.path("html_url").asString("").strip();
            String desc = WebSearchHttpSupport.cleanText(item.path("description").asString(""));
            String lang = WebSearchHttpSupport.cleanText(item.path("language").asString(""));
            long stars = item.path("stargazers_count").asLong(0L);
            StringBuilder snippet = new StringBuilder();
            if (!lang.isEmpty() || stars > 0) {
                snippet.append('[');
                if (!lang.isEmpty()) {
                    snippet.append(lang);
                }
                if (stars > 0) {
                    if (!lang.isEmpty()) {
                        snippet.append(" · ");
                    }
                    snippet.append('★').append(stars);
                }
                snippet.append("] ");
            }
            snippet.append(desc);
            String updated = WebSearchHttpSupport.normalizeDate(item.path("updated_at").asString(""));
            if (!title.isEmpty() || !hitUrl.isEmpty()) {
                hits.add(new SearchHit(title, hitUrl,
                        WebSearchHttpSupport.truncate(snippet.toString().strip(), WebSearchHttpSupport.MAX_SNIPPET_CHARS),
                        updated, List.of(source), Math.max(0.1, baseScore - idx * 0.03)));
                idx++;
            }
        }
        return hits;
    }

    static List<SearchHit> parseStackExchange(ObjectMapper mapper, String body, String source, double baseScore) {
        JsonNode items = mapper.readTree(body).path("items");
        List<SearchHit> hits = new ArrayList<>();
        int idx = 0;
        for (JsonNode item : items) {
            String title = WebSearchHttpSupport.cleanText(item.path("title").asString(""));
            String hitUrl = item.path("link").asString("").strip();
            int answers = item.path("answer_count").asInt(0);
            int score = item.path("score").asInt(0);
            boolean answered = item.path("is_answered").asBoolean(false);
            List<String> tags = new ArrayList<>();
            for (JsonNode tag : item.path("tags")) {
                String value = tag.asString("").strip();
                if (!value.isEmpty() && tags.size() < 4) {
                    tags.add(value);
                }
            }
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

    static List<SearchHit> parseHackerNews(ObjectMapper mapper, String body, String source, double baseScore) {
        JsonNode items = mapper.readTree(body).path("hits");
        List<SearchHit> hits = new ArrayList<>();
        int idx = 0;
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

    static List<SearchHit> parseOpenAlex(ObjectMapper mapper, String body, String source, double baseScore) {
        JsonNode items = mapper.readTree(body).path("results");
        List<SearchHit> hits = new ArrayList<>();
        int idx = 0;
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

    private static String childText(Element parent, String tag) {
        NodeList list = parent.getElementsByTagName(tag);
        if (list.getLength() == 0) {
            return "";
        }
        String text = list.item(0).getTextContent();
        return text == null ? "" : text;
    }
}
