package com.pilot.core.mcp;

import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * MCP 服务器 args 输入的智能解析器：统一支持空格引号简写与 JSON 字符串数组两种格式
 */
public final class McpArgsParser {

    private McpArgsParser() {
    }

    /**
     * 解析用户输入的 args 文本，{@code null} 或空白返回空列表，语法错误抛面向用户的 {@link McpException}
     */
    public static List<String> parse(String raw) {
        String text = raw == null ? "" : raw.strip();
        if (text.isEmpty()) {
            return List.of();
        }
        // JSON 数组（或误入的 JSON 对象）走严格校验，其余按 shell 简写拆分
        if (text.startsWith("[") || text.startsWith("{")) {
            return parseJson(text);
        }
        return shellSplit(text);
    }

    // 严格按 JSON 字符串数组解析，类型不对直接给出带示例的报错文案
    private static List<String> parseJson(String text) {
        JsonNode root;
        try {
            root = McpJson.parse(text.getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new McpException(
                    "args 看起来是 JSON 数组但解析失败（" + e.getMessage() + "）；示例：[\"-y\", \"@scope/server\"]，或改用空格分隔的简写。");
        }

        // 顶层必须是数组，且每一项都只能是纯字符串
        Checks.isTrue(root.isArray(),
                () -> new McpException("args 的 JSON 格式必须是字符串数组；示例：[\"-y\", \"@scope/server\"]，或改用空格分隔的简写。"));
        List<String> args = new ArrayList<>();
        for (JsonNode item : root) {
            Checks.isTrue(item.isString(),
                    () -> new McpException("args 的 JSON 数组里每个元素都必须是字符串；示例：[\"-y\", \"@scope/server\"]"));
            args.add(item.asString());
        }
        return List.copyOf(args);
    }

    // 按类 shell 规则切分空格与成对引号，保留 Windows 路径里的普通反斜杠
    private static List<String> shellSplit(String text) {
        List<String> args = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean hasToken = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (quote != 0 && c == '\\' && i + 1 < text.length()
                    && (text.charAt(i + 1) == quote || text.charAt(i + 1) == '\\')) {
                // 只把 \" 与 \\ 当作转义，Windows 路径里的普通反斜杠原样保留
                current.append(text.charAt(++i));
                continue;
            }
            if (quote != 0 && c == quote) {
                quote = 0;
                continue;
            }
            if (quote != 0) {
                current.append(c);
                continue;
            }
            if (c == '"' || c == '\'') {
                quote = c;
                hasToken = true;
                continue;
            }
            if (Character.isWhitespace(c)) {
                hasToken = flushArg(args, current, hasToken);
                continue;
            }
            current.append(c);
            hasToken = true;
        }
        Checks.isTrue(quote == 0, () -> new McpException(
                "args 里的引号没有成对；包含空格的参数用引号包住，示例：-y @scope/server \"D:\\my dir\"，或改用 JSON 数组格式。"));
        flushArg(args, current, hasToken);
        return List.copyOf(args);
    }

    // 把当前累积好的参数刷进列表并重置缓冲
    private static boolean flushArg(List<String> args, StringBuilder current, boolean hasToken) {
        if (!hasToken) return false;
        args.add(current.toString());
        current.setLength(0);
        return false;
    }
}
