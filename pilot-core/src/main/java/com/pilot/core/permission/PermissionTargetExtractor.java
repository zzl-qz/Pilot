package com.pilot.core.permission;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.util.Urls;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 工具调用目标抽取器：把各类内置工具与原生 MCP 工具的参数归一化为按逻辑目标分组的匹配候选集
 * <p>
 * 外层列表代表独立目标（如 {@code move_file} 的源与目标路径、{@code apply_patch} 的每个变更文件），
 * 内层列表代表同一目标的等价匹配形式（如 URL 原文、Host 与 Origin）。
 */
final class PermissionTargetExtractor {

    private static final List<String> GENERIC_ARG_KEYS = List.of(
            "path", "file_path", "filePath", "command", "pattern", "target"); // 通用路径与参数抽取键
    private static final List<String> MOVE_ARG_KEYS = List.of(
            "source", "from", "destination", "to", "target"); // 移动文件源/目标参数键
    private static final List<String> PATCH_HEADER_PREFIXES = List.of(
            "*** Add File: ", "*** Update File: ", "*** Delete File: ", "*** Move to: "); // apply_patch 头部前缀

    private PermissionTargetExtractor() {
    }

    static List<List<String>> targetGroups(ToolCall call, boolean allowRule) {
        Map<String, Object> args = call.args() == null ? Map.of() : call.args();
        String name = call.name() == null ? "" : call.name().toLowerCase(Locale.ROOT);
        if (ToolNames.APPLY_PATCH.equals(name)) {
            return patchTargetGroups(args.get("patch"));
        }
        if (ToolNames.ANCHORED_EDIT.equals(name)) {
            return anchoredEditTargetGroups(args.get("files"));
        }
        if (ToolNames.GIT_COMMIT.equals(name)) {
            return stringListTargetGroups(args.get("paths"));
        }
        if (ToolNames.MOVE_FILE.equals(name)) {
            return moveTargetGroups(args);
        }
        if (ToolNames.WEB_FETCH.equals(name)) {
            return webFetchTargetGroups(args);
        }
        if ("mcp_call".equals(name)) {
            return mcpTargetGroups(args);
        }
        if (PermissionRuleMatcher.isNativeMcpTool(name)) {
            return nativeMcpTargetGroups(call.name());
        }
        if ("install_skill".equals(name)) {
            return installSkillTargetGroups(args);
        }
        if (ToolNames.RUN_COMMAND.equals(name)) {
            return PermissionCommandParser.commandTargetGroups(args, allowRule);
        }
        return genericArgTargetGroups(args);
    }

    static List<List<String>> genericArgTargetGroups(Map<String, Object> args) {
        List<List<String>> groups = new ArrayList<>();
        for (String key : GENERIC_ARG_KEYS) {
            Object value = args.get(key);
            if (value instanceof String text && !text.isBlank()) {
                groups.add(List.of(text.strip()));
            } else if (value instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof String text && !text.isBlank()) {
                        groups.add(List.of(text.strip()));
                    }
                }
            }
        }
        return groups;
    }

    /**
     * 将 {@code McpNativeToolAdapter} 生成的 {@code mcp__<server>__<tool>} 还原为等价的 {@code mcp_call} 目标组
     * <p>
     * 若 server/tool 自身含双下划线导致切分存在多义性，枚举全部合法切分并按组返回：
     * {@code deny/ask} 任一组命中即拦截，{@code allow} 须全部切分均获放行（fail-closed）。
     */
    static List<List<String>> nativeMcpTargetGroups(String rawToolName) {
        if (!PermissionRuleMatcher.isNativeMcpTool(rawToolName)) {
            return List.of();
        }
        String body = rawToolName.strip().substring(5);
        List<List<String>> groups = new ArrayList<>();
        int searchFrom = 1;
        while (searchFrom < body.length() - 2) {
            int sep = body.indexOf("__", searchFrom);
            if (sep < 0 || sep + 2 >= body.length()) {
                break;
            }
            String server = body.substring(0, sep);
            String tool = body.substring(sep + 2);
            List<String> candidates = buildMcpCandidates(server, tool);
            if (!candidates.isEmpty()) {
                groups.add(candidates);
            }
            searchFrom = sep + 1;
        }
        if (groups.isEmpty() && !body.isEmpty()) {
            groups.add(List.of(body));
        }
        return groups;
    }

    /**
     * 将 MCP 规则里的特殊字符替换为下划线，以兼容编码后的原生 MCP 工具名匹配
     */
    static String sanitizeMcpSpecifier(String specifier) {
        if (specifier == null || specifier.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(specifier.length());
        for (int i = 0; i < specifier.length(); i++) {
            char ch = specifier.charAt(i);
            boolean keep = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')
                    || ch == '_' || ch == '-' || ch == '/' || ch == ':' || ch == '*' || ch == '?';
            out.append(keep ? ch : '_');
        }
        return out.toString();
    }

    static String stringValue(Object raw) {
        return raw instanceof String text ? text.strip() : "";
    }

    private static List<List<String>> anchoredEditTargetGroups(Object rawFiles) {
        if (rawFiles instanceof Map<?, ?> singleMap) {
            return extractFilePatchPath(singleMap);
        }
        if (!(rawFiles instanceof List<?> files)) {
            return List.of();
        }
        Set<String> paths = new LinkedHashSet<>();
        for (Object item : files) {
            if (item instanceof Map<?, ?> map && map.get("path") instanceof String rawPath && !rawPath.isBlank()) {
                paths.add(rawPath.strip());
            }
        }
        return paths.stream().map(List::of).toList();
    }

    private static List<List<String>> extractFilePatchPath(Map<?, ?> map) {
        if (map.get("path") instanceof String rawPath && !rawPath.isBlank()) {
            return List.of(List.of(rawPath.strip()));
        }
        return List.of();
    }

    private static List<List<String>> stringListTargetGroups(Object rawPaths) {
        // ArgsBinder.convertList 会把标量 String 宽容包装成单元素 List，权限匹配必须覆盖同一形态
        if (rawPaths instanceof String rawPath) {
            return rawPath.isBlank() ? List.of() : List.of(List.of(rawPath.strip()));
        }
        if (!(rawPaths instanceof List<?> list)) {
            return List.of();
        }
        Set<String> paths = new LinkedHashSet<>();
        for (Object item : list) {
            if (item instanceof String rawPath && !rawPath.isBlank()) {
                paths.add(rawPath.strip());
            }
        }
        return paths.stream().map(List::of).toList();
    }

    private static List<List<String>> patchTargetGroups(Object rawPatch) {
        if (!(rawPatch instanceof String patch) || patch.isBlank()) {
            return List.of();
        }
        Set<String> paths = new LinkedHashSet<>();
        for (String line : patch.lines().toList()) {
            String extracted = extractPatchPath(line);
            if (extracted != null && !extracted.isEmpty() && !"/dev/null".equals(extracted)) {
                paths.add(extracted);
            }
        }
        return paths.stream().map(List::of).toList();
    }

    private static String extractPatchPath(String line) {
        for (String prefix : PATCH_HEADER_PREFIXES) {
            if (line.startsWith(prefix)) {
                return line.substring(prefix.length()).strip();
            }
        }
        if (line.startsWith("+++ ") || line.startsWith("--- ")) {
            String value = line.substring(4).strip();
            int tab = value.indexOf('\t');
            if (tab >= 0) {
                value = value.substring(0, tab).strip();
            }
            if (value.startsWith("a/") || value.startsWith("b/")) {
                value = value.substring(2);
            }
            return value;
        }
        return null;
    }

    private static List<List<String>> moveTargetGroups(Map<String, Object> args) {
        List<List<String>> groups = new ArrayList<>();
        for (String key : MOVE_ARG_KEYS) {
            Object value = args.get(key);
            if (value instanceof String text && !text.isBlank()) {
                groups.add(List.of(text.strip()));
            }
        }
        return groups;
    }

    private static List<List<String>> webFetchTargetGroups(Map<String, Object> args) {
        Object value = args.get("url");
        if (!(value instanceof String text) || text.isBlank()) {
            return List.of();
        }
        String raw = text.strip();
        Set<String> candidates = new LinkedHashSet<>();
        candidates.add(raw);
        try {
            URI uri = URI.create(raw);
            if (uri.getHost() != null && !uri.getHost().isBlank()) {
                candidates.add(uri.getHost().toLowerCase(Locale.ROOT));
            }
            String origin = Urls.originOf(raw);
            if (origin != null) {
                candidates.add(origin);
            }
        } catch (IllegalArgumentException ignored) {
            // 非标准 URI 保留原始字符串候选继续匹配
        }
        return List.of(List.copyOf(candidates));
    }

    private static List<List<String>> mcpTargetGroups(Map<String, Object> args) {
        String server = stringValue(args.get("server"));
        String tool = stringValue(args.get("tool"));
        List<String> candidates = buildMcpCandidates(server, tool);
        return candidates.isEmpty() ? List.of() : List.of(candidates);
    }

    private static List<String> buildMcpCandidates(String server, String tool) {
        Set<String> candidates = new LinkedHashSet<>();
        if (!server.isEmpty() && !tool.isEmpty()) {
            candidates.add(server + "/" + tool);
            candidates.add(server + ":" + tool);
        }
        if (!server.isEmpty()) {
            candidates.add(server);
        }
        if (!tool.isEmpty()) {
            candidates.add(tool);
        }
        return List.copyOf(candidates);
    }

    private static List<List<String>> installSkillTargetGroups(Map<String, Object> args) {
        String source = stringValue(args.get("source"));
        String action = stringValue(args.get("action"));
        Set<String> candidates = new LinkedHashSet<>();
        if (!source.isEmpty()) {
            candidates.add(source);
            if (!action.isEmpty()) {
                candidates.add(action + ":" + source);
            }
        }
        return candidates.isEmpty() ? List.of() : List.of(List.copyOf(candidates));
    }
}
