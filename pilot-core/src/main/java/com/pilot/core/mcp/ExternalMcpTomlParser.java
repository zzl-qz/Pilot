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

    /**
     * 解析 Codex TOML 文本里的全部 [mcp_servers.*] 配置，其他节直接跳过
     */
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

    // 处理单条逻辑行：遇到 [节头] 就切换当前归属服务器，否则按 key = value 写入当前节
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

    // 判断是否为普通 TOML 表头 [xxx]（排除数组表头 [[xxx]]）
    private static boolean isTableHeader(String line) {
        return line.startsWith("[") && line.endsWith("]") && !line.startsWith("[[");
    }

    /**
     * 把跨多行书写的方括号数组（比如 args = [ ... ]）拼回同一条逻辑行，方便后面逐行解析
     */
    private static List<String> joinMultilineArrays(String content) {
        List<String> result = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        int bracketDepth = 0;

        // 逐行去掉 # 注释并追踪顶层 [ ] 深度，只要括号还没闭合就继续往同一条逻辑行后面拼
        for (String rawLine : content.split("\\R", -1)) {
            String noComment = stripComment(rawLine);
            appendSegment(buffer, noComment, bracketDepth);
            bracketDepth = Math.max(0, bracketDepth + countBracketDelta(noComment));
            if (bracketDepth == 0) {
                result.add(buffer.toString());
            }
        }

        // 文件末尾括号未闭合时兜底吐出残留缓冲，避免丢配置
        if (bracketDepth > 0 && !buffer.isEmpty()) {
            result.add(buffer.toString());
        }
        return result;
    }

    // 括号深度 > 0 时追加到当前多行缓冲，否则重置缓冲开始新行
    private static void appendSegment(StringBuilder buffer, String segment, int bracketDepth) {
        if (bracketDepth > 0) {
            buffer.append(' ').append(segment.strip());
        } else {
            buffer.setLength(0);
            buffer.append(segment);
        }
    }

    // 统计一行里引号外的 [ 和 ] 净增减量
    private static int countBracketDelta(String line) {
        int delta = 0;
        for (int index : topLevelIndices(line, '[', ']')) {
            delta += line.charAt(index) == '[' ? 1 : -1;
        }
        return delta;
    }

    // 解析 [mcp_servers.<name>] 或 [mcp_servers.<name>.<subSection>] 表头，非 mcp_servers 节返回 null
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

    // 拆分 key = value 并写入对应服务器字段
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

    // 按当前所在子节分发字段：.env / .http_headers 或服务器根字段
    private static void assignField(MutableServer server, String subSection, String key, String rawValue) {
        if ("env".equals(subSection)) {
            server.env.put(key, unquoteString(rawValue));
        } else if ("http_headers".equals(subSection) || "headers".equals(subSection)) {
            server.headers.put(key, unquoteString(rawValue));
        } else if (subSection.isEmpty()) {
            applyRootField(server, key, rawValue);
        }
    }

    // 将服务器根节下的已知字段映射到 MutableServer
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

    // 解析 TOML 字符串数组 ["a", "b"]，引号里的逗号不会被误切
    private static List<String> parseStringArray(String rawValue) {
        if (!rawValue.startsWith("[") || !rawValue.endsWith("]")) {
            return List.of();
        }
        String body = rawValue.substring(1, rawValue.length() - 1).strip();
        if (body.isEmpty()) {
            return List.of();
        }

        // 只在引号外的顶层逗号切分，逐个去引号并忽略尾随逗号产生的空段
        List<String> items = new ArrayList<>();
        for (String part : splitTopLevel(body, ',')) {
            String trimmed = part.strip();
            if (!trimmed.isEmpty()) {
                items.add(unquoteString(trimmed));
            }
        }
        return items;
    }

    // 解析 TOML 内联表 { K1 = "V1", K2 = "V2" }
    private static Map<String, String> parseInlineTable(String rawValue) {
        if (!rawValue.startsWith("{") || !rawValue.endsWith("}")) {
            return Map.of();
        }

        // 按顶层逗号切出每一对 k = v，跳过格式残缺或空键的条目
        String body = rawValue.substring(1, rawValue.length() - 1).strip();
        Map<String, String> table = new LinkedHashMap<>();
        for (String pair : splitTopLevel(body, ',')) {
            int equalsIndex = findTopLevelChar(pair, '=');
            if (equalsIndex <= 0) continue;
            String key = unquoteString(pair.substring(0, equalsIndex).strip());
            if (key.isEmpty()) continue;
            table.put(key, unquoteString(pair.substring(equalsIndex + 1).strip()));
        }
        return table;
    }

    // 按顶层点号拆开表头路径，兼容带引号的含点服务器名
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

    // 按引号外的顶层分隔符切分字符串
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

    // 找第一个出现在引号外的目标字符，找不到返回 -1
    private static int findTopLevelChar(String text, char target) {
        List<Integer> hits = topLevelIndices(text, target, target);
        return hits.isEmpty() ? -1 : hits.getFirst();
    }

    // 截掉行内引号外的 # 注释尾巴
    private static String stripComment(String line) {
        int hashIndex = findTopLevelChar(line, '#');
        return hashIndex < 0 ? line : line.substring(0, hashIndex);
    }

    /**
     * 线性扫描找出所有不在单/双引号内部的目标字符下标，双引号里遇到反斜杠直接跳过下一位防误关引号
     */
    private static List<Integer> topLevelIndices(String text, char firstTarget, char secondTarget) {
        List<Integer> positions = new ArrayList<>();
        char activeQuote = 0;

        // 一次线性扫完，不用正则防回溯，精准区分单引号字面量与双引号转义
        for (int i = 0; i < text.length(); i++) {
            char current = text.charAt(i);
            if (activeQuote == '"' && current == '\\' && i + 1 < text.length()) {
                i++;
                continue;
            }
            if (activeQuote != 0 && current == activeQuote) {
                activeQuote = 0;
                continue;
            }
            if (activeQuote != 0) continue;
            if (current == '"' || current == '\'') {
                activeQuote = current;
                continue;
            }
            if (current == firstTarget || current == secondTarget) positions.add(i);
        }
        return positions;
    }

    // 剥离成对单/双引号，双引号内容顺带做常见转义还原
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

    // 还原双引号字符串内的 \n \r \t \\ \" 转义序列
    private static String unescapeDoubleQuoted(String inner) {
        StringBuilder decoded = new StringBuilder(inner.length());
        for (int i = 0; i < inner.length(); i++) {
            char current = inner.charAt(i);
            if (current == '\\' && i + 1 < inner.length()) {
                decoded.append(unescapeChar(inner.charAt(++i)));
            } else {
                decoded.append(current);
            }
        }
        return decoded.toString();
    }

    // 映射单个反斜杠后的转义字符
    private static char unescapeChar(char escaped) {
        return switch (escaped) {
            case 'n' -> '\n';
            case 'r' -> '\r';
            case 't' -> '\t';
            case '\\' -> '\\';
            case '"' -> '"';
            default -> escaped;
        };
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
