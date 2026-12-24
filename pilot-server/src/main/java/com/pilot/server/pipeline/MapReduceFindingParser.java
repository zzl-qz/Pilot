package com.pilot.server.pipeline;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.kit.wire.Jsons;
import com.pilot.server.pipeline.AgenticMapReduceRunner.Finding;
import com.pilot.server.pipeline.DeterministicSelectorEngine.Candidate;

import tools.jackson.databind.JsonNode;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 模型有时只回一个数组，有时还会附带思考过程和解释。这里把不同写法整理成同一份问题清单。
 */
@Slf4j
final class MapReduceFindingParser {

    private static final Pattern THINK_BLOCK = Pattern.compile("(?is)<think>.*?</think>"); // 思考块剥离模式
    private static final Pattern FENCED_BLOCK = Pattern.compile("(?is)```(?:json)?\\s*(.*?)\\s*```"); // Markdown 代码块提取模式
    private static final Set<String> VALID_SEVERITIES = Set.of("HIGH", "MEDIUM", "LOW"); // 允许的严重度取值

    @Getter
    private static class JsonExtraction {
        static final JsonExtraction NONE = new JsonExtraction(List.of(), false);

        private final List<Finding> findings; // 提取出的发现列表
        private final boolean parsed; // 是否成功解析到合法 JSON 结构

        JsonExtraction(List<Finding> findings, boolean parsed) {
            this.findings = findings;
            this.parsed = parsed;
        }
    }

    private MapReduceFindingParser() {
    }

    /** 从模型回复里找问题清单，区分没发现问题和没按要求返回格式。 */
    static List<Finding> parseFindings(String raw, List<Candidate> shard) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        // 思考过程可能也带有示例，先去掉再找正式答案。
        String cleaned = THINK_BLOCK.matcher(raw).replaceAll("").strip();
        if (cleaned.isEmpty()) {
            return List.of();
        }
        // 优先看代码块，里面没有可用结果再从整段文字中找。
        JsonExtraction fenced = extractFromFencedBlocks(cleaned, shard);
        if (fenced.isParsed()) {
            return fenced.getFindings();
        }
        JsonExtraction scanned = extractFromBalancedJson(cleaned, shard);
        if (scanned.isParsed()) {
            return scanned.getFindings();
        }
        String lower = cleaned.toLowerCase(Locale.ROOT);
        if ("[]".equals(cleaned) || lower.contains("无问题") || lower.contains("no issues")) {
            return List.of();
        }
        // 还有文字却读不成清单时，保留一条备注让人复查，位置暂借第一段代码的。
        Candidate fallback = firstCandidate(shard);
        return List.of(new Finding(fallback == null ? "" : fallback.file(), fallback == null ? 1 : fallback.startLine(),
            "MEDIUM", "shard_note", cleaned.length() > 300 ? cleaned.substring(0, 300) + "…" : cleaned, ""));
    }

    /** 多批查到同一个问题时保留最早收集到的一条，其他条目的顺序不变。 */
    static List<Finding> deduplicate(List<Finding> raw) {
        Map<String, Finding> unique = new LinkedHashMap<>();
        for (Finding item : raw) {
            unique.putIfAbsent(item.dedupKey(), item);
        }
        return List.copyOf(unique.values());
    }

    /** 前面的代码块可能只是空数组示例，继续找后面的实际结果。 */
    private static JsonExtraction extractFromFencedBlocks(String text, List<Candidate> shard) {
        Matcher matcher = FENCED_BLOCK.matcher(text);
        JsonExtraction emptyCandidate = JsonExtraction.NONE;
        while (matcher.find()) {
            String body = matcher.group(1).strip();
            if (body.isEmpty()) continue;
            JsonExtraction extracted = extractFromBalancedJson(body, shard);
            if (!extracted.isParsed()) continue;
            if (!extracted.getFindings().isEmpty()) return extracted;
            emptyCandidate = extracted;
        }
        return emptyCandidate;
    }

    /** 先找数组，再兼容单个问题或把清单包在对象里的写法。 */
    private static JsonExtraction extractFromBalancedJson(String text, List<Candidate> shard) {
        JsonExtraction arrayResult = scanBalancedByDelimiter(text, '[', ']', shard);
        if (arrayResult.isParsed() && !arrayResult.getFindings().isEmpty()) {
            return arrayResult;
        }
        JsonExtraction objectResult = scanBalancedByDelimiter(text, '{', '}', shard);
        if (objectResult.isParsed() && !objectResult.getFindings().isEmpty()) {
            return objectResult;
        }
        return arrayResult.isParsed() ? arrayResult : objectResult;
    }

    /** 在夹杂说明文字的回复里，逐段尝试成对括号圈出的内容。 */
    private static JsonExtraction scanBalancedByDelimiter(String text, char open, char close, List<Candidate> shard) {
        JsonExtraction emptyMatch = JsonExtraction.NONE;
        int pos = text.indexOf(open);
        while (pos >= 0) {
            int end = findBalancedEnd(text, pos, open, close);
            if (end <= pos) {
                // 这个左括号没有配对，里面仍可能有一段完整的结果。
                pos = text.indexOf(open, pos + 1);
                continue;
            }
            JsonExtraction parsed = tryParseJsonNode(text.substring(pos, end + 1), shard);
            pos = text.indexOf(open, end + 1);
            if (!parsed.isParsed()) continue;
            if (!parsed.getFindings().isEmpty()) return parsed;
            // 空结果留到最后用，后面若有实际问题就优先采用。
            emptyMatch = parsed;
        }
        return emptyMatch;
    }

    /** 找到和起点配对的右括号，字符串里的括号只当普通文字。 */
    private static int findBalancedEnd(String source, int openPos, char openChar, char closeChar) {
        int nesting = 0;
        boolean insideQuotes = false;
        for (int index = openPos; index < source.length(); index++) {
            char current = source.charAt(index);
            // 转义的引号不会结束字符串，连同反斜杠一起跳过。
            if (insideQuotes && current == '\\') {
                index++;
                continue;
            }
            if (insideQuotes && current == '"') {
                insideQuotes = false;
                continue;
            }
            if (insideQuotes) continue;
            if (current == '"') {
                insideQuotes = true;
                continue;
            }
            // 里面还嵌着同类括号时，先配完内层才能结束这一段。
            if (current == openChar) {
                nesting++;
                continue;
            }
            if (current == closeChar && --nesting == 0) return index;
        }
        return -1;
    }

    /** 括号配平后还要尝试解析，失败时让调用方继续找下一段。 */
    private static JsonExtraction tryParseJsonNode(String json, List<Candidate> shard) {
        try {
            JsonNode node = Jsons.readTree(json);
            if (node == null) {
                return JsonExtraction.NONE;
            }
            // 只接受数组或对象，单个数值或字符串没法表示一条问题。
            if (node.isArray()) {
                return parseArrayNode(node, shard);
            }
            if (node.isObject()) {
                return parseObjectNode(node, shard);
            }
        } catch (RuntimeException e) {
            log.debug("解析 Map 分片 JSON 候选片段失败，继续扫描: {}", e.getMessage());
        }
        return JsonExtraction.NONE;
    }

    /** 空数组是有效回答，只有字符串或数字的非空数组则继续往下找。 */
    private static JsonExtraction parseArrayNode(JsonNode array, List<Candidate> shard) {
        if (array.isEmpty()) {
            return new JsonExtraction(List.of(), true);
        }
        boolean sawObject = false;
        List<Finding> out = new ArrayList<>();
        // 数组里混有说明文字时，仍可逐条取出其中的问题对象。
        for (JsonNode item : array) {
            if (!item.isObject()) {
                continue;
            }
            sawObject = true;
            Finding finding = toFinding(item, shard);
            if (finding != null) {
                out.add(finding);
            }
        }
        return sawObject ? new JsonExtraction(out, true) : JsonExtraction.NONE;
    }

    /** 兼容几种常见的清单字段，没包清单时尝试把对象本身当作一条问题。 */
    private static JsonExtraction parseObjectNode(JsonNode obj, List<Candidate> shard) {
        for (String key : List.of("findings", "issues", "results")) {
            JsonNode nested = obj.get(key);
            if (nested != null && nested.isArray()) {
                return parseArrayNode(nested, shard);
            }
        }
        Finding single = toFinding(obj, shard);
        return single == null ? JsonExtraction.NONE : new JsonExtraction(List.of(single), true);
    }

    /** 至少要有问题描述，缺少文件或行号时借用本批第一段代码的位置。 */
    private static Finding toFinding(JsonNode item, List<Candidate> shard) {
        String summary = item.path("summary").asString("").strip();
        if (summary.isEmpty()) {
            return null;
        }
        Candidate fallback = firstCandidate(shard);
        String defaultFile = fallback == null ? "" : fallback.file();
        int defaultLine = fallback == null ? 1 : fallback.startLine();
        return new Finding(item.path("file").asString(defaultFile).strip().replace('\\', '/'),
            item.path("line").asInt(defaultLine),
            normalizeSeverity(item.path("severity").asString("MEDIUM")),
            item.path("category").asString("general").strip(), summary, item.path("fix").asString("").strip());
    }

    private static Candidate firstCandidate(List<Candidate> shard) {
        return shard == null || shard.isEmpty() ? null : shard.getFirst();
    }

    private static String normalizeSeverity(String raw) {
        String upper = raw == null ? "MEDIUM" : raw.strip().toUpperCase(Locale.ROOT);
        return VALID_SEVERITIES.contains(upper) ? upper : "MEDIUM";
    }
}
