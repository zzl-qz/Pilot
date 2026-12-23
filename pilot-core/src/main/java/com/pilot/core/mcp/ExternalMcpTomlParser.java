package com.pilot.core.mcp;

import lombok.Getter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 面向 Codex {@code config.toml} 的轻量零依赖 {@code [mcp_servers.*]} 只读解析器
 * <p>
 * 仅提取 {@code [mcp_servers.<name>]} 及其 {@code .env}/{@code .http_headers} 子节，
 * 使用线性字符扫描避免正则回溯风险。
 */
final class ExternalMcpTomlParser {

    private static final String SECTION_PREFIX = "mcp_servers."; // Codex MCP 表节前缀

    private ExternalMcpTomlParser() {
    }

    @Getter
    static class ParsedEntry {

        private final String name; // 服务器名称
        private final String transport; // 传输类型
        private final String command; // 本地启动命令
        private final List<String> args; // 启动参数列表
        private final Map<String, String> env; // 环境变量
        private final String url; // 远程地址
        private final Map<String, String> headers; // 远程请求头
        private final boolean disabled; // 是否禁用

        ParsedEntry(String name, String transport, String command, List<String> args, Map<String, String> env,
                String url, Map<String, String> headers, boolean disabled) {
            this.name = name;
            this.transport = transport;
            this.command = command;
            this.args = args;
            this.env = env;
            this.url = url;
            this.headers = headers;
            this.disabled = disabled;
        }
    }

    static List<ParsedEntry> parseMcpServers(String tomlContent) {
        if (tomlContent == null || tomlContent.isBlank()) {
            return List.of();
        }
        Map<String, MutableServer> servers = new LinkedHashMap<>();
        SectionTarget currentSection = null;
        for (String logicalLine : joinMultilineArrays(tomlContent)) {
            String cleaned = stripComment(logicalLine).strip();
            if (!cleaned.isEmpty()) {
                currentSection = handleLogicalLine(cleaned, currentSection, servers);
            }
        }
        return servers.values().stream().map(MutableServer::toParsedEntry).toList();
    }

    private static SectionTarget handleLogicalLine(String cleaned, SectionTarget currentSection,
            Map<String, MutableServer> servers) {
        if (isTableHeader(cleaned)) {
            SectionTarget nextSection = parseSectionHeader(cleaned.substring(1, cleaned.length() - 1).strip());
            if (nextSection != null) {
                servers.computeIfAbsent(nextSection.getServerName(), MutableServer::new);
            }
            return nextSection;
        }
        if (currentSection != null) {
            applyKeyValue(servers.get(currentSection.getServerName()), currentSection.getSubSection(), cleaned);
        }
        return currentSection;
    }

    private static boolean isTableHeader(String line) {
        return line.startsWith("[") && line.endsWith("]") && !line.startsWith("[[");
    }

    private static List<String> joinMultilineArrays(String content) {
        List<String> result = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        int bracketDepth = 0;
        for (String rawLine : content.split("\\R", -1)) {
            String noComment = stripComment(rawLine);
            appendSegment(buffer, noComment, bracketDepth);
            bracketDepth = Math.max(0, bracketDepth + countBracketDelta(noComment));
            if (bracketDepth == 0) {
                result.add(buffer.toString());
            }
        }
        if (bracketDepth > 0 && !buffer.isEmpty()) {
            result.add(buffer.toString());
        }
        return result;
    }

    private static void appendSegment(StringBuilder buffer, String segment, int bracketDepth) {
        if (bracketDepth > 0) {
            buffer.append(' ').append(segment.strip());
        } else {
            buffer.setLength(0);
            buffer.append(segment);
        }
    }

    private static int countBracketDelta(String line) {
        int delta = 0;
        for (int index : topLevelIndices(line, '[', ']')) {
            delta += line.charAt(index) == '[' ? 1 : -1;
        }
        return delta;
    }

    private static SectionTarget parseSectionHeader(String headerBody) {
        if (!headerBody.startsWith(SECTION_PREFIX)) {
            return null;
        }
        List<String> segments = splitDottedKey(headerBody.substring(SECTION_PREFIX.length()));
        if (segments.isEmpty() || segments.getFirst().isBlank()) {
            return null;
        }
        String serverName = segments.getFirst();
        String subSection = segments.size() >= 2 ? segments.get(1).toLowerCase(Locale.ROOT) : "";
        return new SectionTarget(serverName, subSection);
    }

    private static void applyKeyValue(MutableServer server, String subSection, String line) {
        int equalsIndex = findTopLevelChar(line, '=');
        if (equalsIndex <= 0) {
            return;
        }
        String key = unquoteString(line.substring(0, equalsIndex).strip());
        String rawValue = line.substring(equalsIndex + 1).strip();
        if (!key.isEmpty()) {
            assignField(server, subSection, key, rawValue);
        }
    }

    private static void assignField(MutableServer server, String subSection, String key, String rawValue) {
        if ("env".equals(subSection)) {
            server.env.put(key, unquoteString(rawValue));
        } else if ("http_headers".equals(subSection) || "headers".equals(subSection)) {
            server.headers.put(key, unquoteString(rawValue));
        } else if (subSection.isEmpty()) {
            applyRootField(server, key, rawValue);
        }
    }

    private static void applyRootField(MutableServer server, String key, String rawValue) {
        switch (key) {
            case "command" -> server.command = unquoteString(rawValue);
            case "args" -> server.args = parseStringArray(rawValue);
            case "url", "http_url", "serverUrl" -> server.url = unquoteString(rawValue);
            case "type", "transport" -> server.transport = unquoteString(rawValue);
            case "env" -> server.env.putAll(parseInlineTable(rawValue));
            case "http_headers", "headers" -> server.headers.putAll(parseInlineTable(rawValue));
            case "disabled" -> server.disabled = "true".equalsIgnoreCase(rawValue);
            case "enabled" -> server.disabled = "false".equalsIgnoreCase(rawValue);
            default -> {
                // 忽略未知扩展字段以保持只读前向兼容
            }
        }
    }

    private static List<String> parseStringArray(String rawValue) {
        if (!rawValue.startsWith("[") || !rawValue.endsWith("]")) {
            return List.of();
        }
        String body = rawValue.substring(1, rawValue.length() - 1).strip();
        if (body.isEmpty()) {
            return List.of();
        }
        List<String> items = new ArrayList<>();
        for (String part : splitTopLevel(body, ',')) {
            String trimmed = part.strip();
            if (!trimmed.isEmpty()) {
                items.add(unquoteString(trimmed));
            }
        }
        return items;
    }

    private static Map<String, String> parseInlineTable(String rawValue) {
        if (!rawValue.startsWith("{") || !rawValue.endsWith("}")) {
            return Map.of();
        }
        String body = rawValue.substring(1, rawValue.length() - 1).strip();
        Map<String, String> table = new LinkedHashMap<>();
        for (String pair : splitTopLevel(body, ',')) {
            int equalsIndex = findTopLevelChar(pair, '=');
            if (equalsIndex > 0) {
                String key = unquoteString(pair.substring(0, equalsIndex).strip());
                String value = unquoteString(pair.substring(equalsIndex + 1).strip());
                if (!key.isEmpty()) {
                    table.put(key, value);
                }
            }
        }
        return table;
    }

    private static List<String> splitDottedKey(String keyPath) {
        List<String> segments = new ArrayList<>();
        for (String part : splitTopLevel(keyPath, '.')) {
            String cleaned = unquoteString(part.strip());
            if (!cleaned.isEmpty()) {
                segments.add(cleaned);
            }
        }
        return segments;
    }

    private static List<String> splitTopLevel(String text, char delimiter) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        for (int index : topLevelIndices(text, delimiter, delimiter)) {
            parts.add(text.substring(start, index));
            start = index + 1;
        }
        parts.add(text.substring(start));
        return parts;
    }

    private static int findTopLevelChar(String text, char target) {
        List<Integer> hits = topLevelIndices(text, target, target);
        return hits.isEmpty() ? -1 : hits.getFirst();
    }

    private static String stripComment(String line) {
        int hashIndex = findTopLevelChar(line, '#');
        return hashIndex < 0 ? line : line.substring(0, hashIndex);
    }

    private static List<Integer> topLevelIndices(String text, char firstTarget, char secondTarget) {
        List<Integer> positions = new ArrayList<>();
        char activeQuote = 0;
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (activeQuote != 0) {
                if (current == '\\' && activeQuote == '"' && i + 1 < text.length()) {
                    i++;
                } else if (current == activeQuote) {
                    activeQuote = 0;
                }
            } else if (current == '"' || current == '\'') {
                activeQuote = current;
            } else if (current == firstTarget || current == secondTarget) {
                positions.add(i);
            }
        }
        return positions;
    }

    private static String unquoteString(String rawText) {
        if (rawText.length() < 2) {
            return rawText;
        }
        char first = rawText.charAt(0);
        char last = rawText.charAt(rawText.length() - 1);
        if (first == '\'' && last == '\'') {
            return rawText.substring(1, rawText.length() - 1);
        }
        if (first != '"' || last != '"') {
            return rawText;
        }
        return unescapeDoubleQuoted(rawText.substring(1, rawText.length() - 1));
    }

    private static String unescapeDoubleQuoted(String inner) {
        StringBuilder decoded = new StringBuilder(inner.length());
        for (int i = 0; i < inner.length(); i++) {
            char current = inner.charAt(i);
            if (current == '\\' && i + 1 < inner.length()) {
                char escaped = inner.charAt(++i);
                decoded.append(switch (escaped) {
                    case 'n' -> '\n';
                    case 'r' -> '\r';
                    case 't' -> '\t';
                    case '\\' -> '\\';
                    case '"' -> '"';
                    default -> escaped;
                });
            } else {
                decoded.append(current);
            }
        }
        return decoded.toString();
    }

    @Getter
    private static class SectionTarget {

        private final String serverName; // 表节归属服务器名
        private final String subSection; // 子节名称（env/http_headers/空）

        private SectionTarget(String serverName, String subSection) {
            this.serverName = serverName;
            this.subSection = subSection;
        }
    }

    private static class MutableServer {

        final String name; // 服务器名
        String transport = ""; // 传输类型
        String command = ""; // 本地启动命令
        List<String> args = List.of(); // 启动参数
        final Map<String, String> env = new LinkedHashMap<>(); // 环境变量
        String url = ""; // 远程服务地址
        final Map<String, String> headers = new LinkedHashMap<>(); // 远程请求头
        boolean disabled; // 是否禁用

        MutableServer(String name) {
            this.name = name;
        }

        ParsedEntry toParsedEntry() {
            return new ParsedEntry(name, transport, command, List.copyOf(args), Map.copyOf(env), url,
                    Map.copyOf(headers), disabled);
        }
    }
}
