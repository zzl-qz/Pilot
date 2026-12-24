package com.pilot.core.model;

import com.pilot.core.util.Texts;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

/**
 * 模型有时会把工具参数包在代码块里，或者漏写 Windows 路径里的转义符。
 * 这些能还原的格式问题可以修。参数重复、对象没写完或给了两份参数时，不能替模型猜该用哪一份。
 */
final class ToolJsonRepair {

    private static final int MAX_PARSE_DETAIL_CHARS = 140; // 解析错误详情截断长度上限

    private ToolJsonRepair() {
    }

    // 每次调用只能交给工具一份参数
    static JsonNode parseToolObject(ObjectMapper mapper, String raw, String toolName) {
        // 多写一个尾逗号没关系，两个同名字段却不能让后一个悄悄覆盖前一个
        ObjectReader reader = mapper.reader()
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .with(JsonReadFeature.ALLOW_TRAILING_COMMA);

        // 能直接读就别改原文，尤其不要把本来合法的转义再处理一次
        try {
            JsonNode parsed = reader.readTree(raw);
            JsonNode resolved = unwrapObjectNode(reader, parsed);
            if (resolved != null) {
                return resolved;
            }
            throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL,
                    formatMessage(toolName, "参数必须为 JSON 对象", null, raw));
        } catch (ModelClientException e) {
            throw e;
        } catch (RuntimeException primaryFailure) {
            // 只有没读懂 JSON 才尝试修复。能读懂但类型不对的参数已经在上面拒绝了
            JsonNode repaired = tryRepairAndParse(reader, raw, true);
            if (repaired != null) {
                return repaired;
            }
            throw new ModelClientException(ModelFailureKind.MALFORMED_TOOL_CALL,
                    formatMessage(toolName, "参数不是合法 JSON", primaryFailure, raw), primaryFailure);
        }
    }

    // 有的中转服务会把整个参数对象又转成字符串，这里只多拆一层
    private static JsonNode unwrapObjectNode(ObjectReader reader, JsonNode parsed) {
        if (parsed == null) {
            return null;
        }
        if (parsed.isObject()) {
            return parsed;
        }
        if (!parsed.isString()) {
            return null;
        }

        // 拆出来的内容也得按同一套规则检查，不能跳过重复字段检查
        String inner = parsed.asString();
        if (inner == null || inner.isBlank()) {
            return null;
        }
        JsonNode direct = tryReadTree(reader, inner);
        if (direct != null && direct.isObject()) {
            return direct;
        }
        return tryRepairAndParse(reader, inner, false);
    }

    // 每修一处就试着读一次，能读了就停。最后才考虑去掉对象后面多写的说明
    private static JsonNode tryRepairAndParse(ObjectReader reader, String raw, boolean allowUnwrap) {
        if (raw == null || raw.isBlank()) return null;
        String stripped = stripCodeFence(raw);
        JsonNode fromStripped = parseCandidate(reader, stripped, allowUnwrap);
        if (fromStripped != null) return fromStripped;
        String sanitized = sanitizeJsonStringLiterals(stripped);
        JsonNode fromSanitized = sanitized.equals(stripped) ? null : parseCandidate(reader, sanitized, allowUnwrap);
        if (fromSanitized != null) return fromSanitized;
        String balanced = extractBalancedJsonObject(sanitized);
        if (balanced == null || balanced.equals(sanitized)) return null;
        return parseCandidate(reader, balanced, allowUnwrap);
    }

    // 已经拆过一层的字符串，不能再当成新的参数包装反复拆
    private static JsonNode parseCandidate(ObjectReader reader, String candidate, boolean allowUnwrap) {
        JsonNode node = tryReadTree(reader, candidate);
        if (node == null) {
            return null;
        }
        if (node.isObject()) {
            return node;
        }
        return allowUnwrap ? unwrapObjectNode(reader, node) : null;
    }

    // 这次没读懂还可以换个办法，最后报错时用最初解析失败的原因
    private static JsonNode tryReadTree(ObjectReader reader, String text) {
        try {
            return reader.readTree(text);
        } catch (RuntimeException failure) {
            return null;
        }
    }

    // 剥掉模型偶尔包在工具 JSON 外层的 ```json ... ``` 围栏
    private static String stripCodeFence(String raw) {
        String text = raw.strip();
        if (!text.startsWith("```")) {
            return text;
        }

        // 跳过首行围栏与语言标识，再剥除结尾闭合的 ```
        int nl = text.indexOf('\n');
        if (nl <= 0) {
            return text;
        }
        text = text.substring(nl + 1).strip();
        if (text.endsWith("```")) {
            text = text.substring(0, text.length() - 3).strip();
        }
        return text;
    }

    /**
     * 仅在 JSON 字符串字面量内转义裸换行/回车/制表符与非法单反斜杠（如 Windows 路径 \U / \p）
     */
    static String sanitizeJsonStringLiterals(String text) {
        StringBuilder out = new StringBuilder(text.length() + 16);
        boolean inString = false;
        int i = 0;

        // 引号外的换行只是排版，只有引号内的换行才需要转义
        while (i < text.length()) {
            char c = text.charAt(i);
            if (!inString) {
                inString = c == '"';
                out.append(c);
                i++;
                continue;
            }
            if (c == '"') {
                inString = false;
                out.append(c);
                i++;
            } else if (c == '\\') {
                i = appendSanitizedEscape(text, i, out);
            } else if (c == '\n') {
                out.append("\\n");
                i++;
            } else if (c == '\r') {
                out.append("\\r");
                i++;
            } else if (c == '\t') {
                out.append("\\t");
                i++;
            } else if (c < 0x20) {
                out.append(String.format("\\u%04x", (int) c));
                i++;
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    // 例如 Windows 路径里的 \p 不属于 JSON 转义，需要补一个反斜杠。合法转义保持原样
    private static int appendSanitizedEscape(String text, int index, StringBuilder out) {
        if (index + 1 >= text.length()) {
            out.append("\\\\");
            return index + 1;
        }

        // 连同转义后的字符一起跳过，否则转义过的双引号会被当成字符串结尾
        char next = text.charAt(index + 1);
        if (isSimpleJsonEscape(next)) {
            out.append('\\').append(next);
            return index + 2;
        }
        if (next == 'u' && hasFourHexDigits(text, index + 2)) {
            out.append(text, index, index + 6);
            return index + 6;
        }
        out.append("\\\\").append(next);
        return index + 2;
    }

    private static boolean isSimpleJsonEscape(char c) {
        return c == '"' || c == '\\' || c == '/' || c == 'b' || c == 'f' || c == 'n' || c == 'r' || c == 't';
    }

    // Unicode 转义需要完整的四位十六进制数
    private static boolean hasFourHexDigits(String text, int start) {
        if (start + 4 > text.length()) {
            return false;
        }
        for (int i = start; i < start + 4; i++) {
            char h = text.charAt(i);
            boolean hex = (h >= '0' && h <= '9') || (h >= 'a' && h <= 'f') || (h >= 'A' && h <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    // 提取以 { 开头的首个大括号平衡对象，但仅当尾部不含第二个 JSON 结构或冲突字段时才放行
    private static String extractBalancedJsonObject(String text) {
        if (!text.startsWith("{")) return null;
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;

        // 跳过字符串字面量内的括号，数到最外层大括号归零时把剩余尾巴交给 validBalancedPrefix 审查
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString && escaped) {
                escaped = false;
            } else if (inString && c == '\\') {
                escaped = true;
            } else if (inString && c == '"') {
                inString = false;
            } else if (inString) {
                continue;
            } else if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return validBalancedPrefix(text, i + 1);
            }
        }
        return null;
    }

    // 后面还有大括号、方括号，或紧跟逗号、引号，都可能是另一组参数，不能直接丢掉
    private static String validBalancedPrefix(String text, int end) {
        String tail = text.substring(end).stripLeading();
        if (tail.contains("{") || tail.contains("}") || tail.contains("[") || tail.contains("]")
                || tail.startsWith(",") || tail.startsWith("\"")) {
            return null;
        }
        return text.substring(0, end);
    }

    // 组装可读的工具参数错误提示（带上工具名、Jackson 简明原因与脱敏原文片段）
    private static String formatMessage(String toolName, String reason, RuntimeException cause, String raw) {
        String parseDetail = extractParseDetail(cause);
        String namePart = toolName == null || toolName.isBlank() ? "" : "tool=" + toolName.strip();

        // 工具名和出错原因可能只拿到一个，别给用户留个空括号
        String meta;
        if (!namePart.isEmpty() && !parseDetail.isEmpty()) {
            meta = "（" + namePart + ", " + parseDetail + "）";
        } else if (!namePart.isEmpty()) {
            meta = "（" + namePart + "）";
        } else if (!parseDetail.isEmpty()) {
            meta = "（" + parseDetail + "）";
        } else {
            meta = "";
        }
        return "工具调用" + reason + meta + "：" + ModelHttp.snippet(raw);
    }

    // 错误会发回模型，保留它能用来修正参数的原因即可
    private static String extractParseDetail(Throwable cause) {
        if (cause == null) {
            return "";
        }

        // 有些异常会把出错位置和输入内容也拼进消息里，这一段不再重复展示
        String message = cause instanceof JacksonException je && je.getOriginalMessage() != null
                ? je.getOriginalMessage()
                : cause.getMessage();
        if (message == null || message.isBlank()) {
            return "";
        }
        int sourceIdx = message.indexOf("\n at [Source:");
        if (sourceIdx > 0) {
            message = message.substring(0, sourceIdx);
        }
        return Texts.oneLine(message, MAX_PARSE_DETAIL_CHARS);
    }
}
