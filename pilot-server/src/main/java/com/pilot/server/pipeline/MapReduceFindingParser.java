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
 * MapReduce 分片输出解析与去重工具：从含思考标签、代码块或包装对象的模型输出中稳健提取结构化 {@link Finding}。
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

    static List<Finding> parseFindings(String raw, List<Candidate> shard) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String cleaned = THINK_BLOCK.matcher(raw).replaceAll("").strip();
        if (cleaned.isEmpty()) {
            return List.of();
        }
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
        Candidate fallback = firstCandidate(shard);
        return List.of(new Finding(fallback == null ? "" : fallback.file(), fallback == null ? 1 : fallback.startLine(),
            "MEDIUM", "shard_note", cleaned.length() > 300 ? cleaned.substring(0, 300) + "…" : cleaned, ""));
    }

    static List<Finding> deduplicate(List<Finding> raw) {
        Map<String, Finding> unique = new LinkedHashMap<>();
        for (Finding item : raw) {
            unique.putIfAbsent(item.dedupKey(), item);
        }
        return List.copyOf(unique.values());
    }

    private static JsonExtraction extractFromFencedBlocks(String text, List<Candidate> shard) {
        Matcher matcher = FENCED_BLOCK.matcher(text);
        JsonExtraction emptyCandidate = JsonExtraction.NONE;
        while (matcher.find()) {
            String body = matcher.group(1).strip();
            if (body.isEmpty()) {
                continue;
            }
            JsonExtraction extracted = extractFromBalancedJson(body, shard);
            if (extracted.isParsed()) {
                if (!extracted.getFindings().isEmpty()) {
                    return extracted;
                }
                emptyCandidate = extracted;
            }
        }
        return emptyCandidate;
    }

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

    private static JsonExtraction scanBalancedByDelimiter(String text, char open, char close, List<Candidate> shard) {
        JsonExtraction emptyMatch = JsonExtraction.NONE;
        int pos = text.indexOf(open);
        while (pos >= 0) {
            int end = findBalancedEnd(text, pos, open, close);
            if (end > pos) {
                JsonExtraction parsed = tryParseJsonNode(text.substring(pos, end + 1), shard);
                if (parsed.isParsed()) {
                    if (!parsed.getFindings().isEmpty()) {
                        return parsed;
                    }
                    emptyMatch = parsed;
                }
                pos = text.indexOf(open, end + 1);
            } else {
                pos = text.indexOf(open, pos + 1);
            }
        }
        return emptyMatch;
    }

    private static int findBalancedEnd(String source, int openPos, char openChar, char closeChar) {
        int nesting = 0;
        boolean insideQuotes = false;
        for (int index = openPos; index < source.length(); index++) {
            char current = source.charAt(index);
            if (insideQuotes) {
                if (current == '\\') {
                    index++;
                } else if (current == '"') {
                    insideQuotes = false;
                }
                continue;
            }
            if (current == '"') {
                insideQuotes = true;
            } else if (current == openChar) {
                nesting++;
            } else if (current == closeChar) {
                nesting--;
                if (nesting == 0) {
                    return index;
                }
            }
        }
        return -1;
    }

    private static JsonExtraction tryParseJsonNode(String json, List<Candidate> shard) {
        try {
            JsonNode node = Jsons.readTree(json);
            if (node == null) {
                return JsonExtraction.NONE;
            }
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

    private static JsonExtraction parseArrayNode(JsonNode array, List<Candidate> shard) {
        if (array.isEmpty()) {
            return new JsonExtraction(List.of(), true);
        }
        boolean sawObject = false;
        List<Finding> out = new ArrayList<>();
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
