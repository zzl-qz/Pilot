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

    /**
     * 按工具类型把入参拆成「逻辑目标组」：不同工具的字段名各不相同，这里统一抽出来给规则匹配器用
     */
    static List<List<String>> targetGroups(ToolCall call, boolean allowRule) {
        Map<String, Object> args = call.args() == null ? Map.of() : call.args();
        String name = call.name() == null ? "" : call.name().toLowerCase(Locale.ROOT);

        // 文件补丁、批量编辑、提交、移动这类多目标工具，必须把涉及的每个文件路径单独成组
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

        // 网络、MCP、技能安装与 Shell 命令各有专用的候选展开规则，其余工具回退通用参数键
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

    /**
     * 从常见路径/命令字段（path/file_path/command 等）抽取通用匹配目标
     */
    static List<List<String>> genericArgTargetGroups(Map<String, Object> args) {
        List<List<String>> groups = new ArrayList<>();
        for (String key : GENERIC_ARG_KEYS) {
            appendTargetValue(args.get(key), groups);
        }
        return groups;
    }

    /**
     * 兼容字符串或字符串列表两种参数形态，跳过空白项后逐个加入目标组
     */
    private static void appendTargetValue(Object value, List<List<String>> groups) {
        if (value instanceof String text) {
            if (!text.isBlank()) groups.add(List.of(text.strip()));
            return;
        }
        if (!(value instanceof List<?> list)) return;
        for (Object item : list) {
            if (item instanceof String text && !text.isBlank()) groups.add(List.of(text.strip()));
        }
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

        // 剥掉 "mcp__" 前缀，按每一个可能的 "__" 切点枚举 (server, tool) 组合防多义绕过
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

        // 名字里完全没有第二个 "__" 时，把整段 body 兜底当成单个目标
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

    /**
     * 抽取 anchored_edit 涉及的所有文件路径（兼容单对象和数组两种传参）
     */
    private static List<List<String>> anchoredEditTargetGroups(Object rawFiles) {
        if (rawFiles instanceof Map<?, ?> singleMap) {
            return extractFilePatchPath(singleMap);
        }
        if (!(rawFiles instanceof List<?> files)) {
            return List.of();
        }

        // 遍历每个文件编辑项抽出 path 并去重，保证每个被改文件都过一遍权限规则
        Set<String> paths = new LinkedHashSet<>();
        for (Object item : files) {
            if (item instanceof Map<?, ?> map && map.get("path") instanceof String rawPath && !rawPath.isBlank()) {
                paths.add(rawPath.strip());
            }
        }
        return paths.stream().map(List::of).toList();
    }

    /**
     * 从单个文件编辑对象里取出 path 字段
     */
    private static List<List<String>> extractFilePatchPath(Map<?, ?> map) {
        if (map.get("path") instanceof String rawPath && !rawPath.isBlank()) {
            return List.of(List.of(rawPath.strip()));
        }
        return List.of();
    }

    /**
     * 抽取字符串列表参数里的所有非空路径，同时兼容模型传成单个字符串的情况
     */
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

    /**
     * 扫描补丁正文里的文件头行，把增/改/删/移动涉及的所有文件路径全部抠出来
     */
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

    /**
     * 识别 apply_patch 头（*** Update File: ...）以及标准 unified diff 的 +++ / --- 路径行
     */
    private static String extractPatchPath(String line) {
        for (String prefix : PATCH_HEADER_PREFIXES) {
            if (line.startsWith(prefix)) {
                return line.substring(prefix.length()).strip();
            }
        }
        if (!line.startsWith("+++ ") && !line.startsWith("--- ")) return null;
        String value = line.substring(4).strip();
        int tab = value.indexOf('\t');
        if (tab >= 0) value = value.substring(0, tab).strip();
        if (value.startsWith("a/") || value.startsWith("b/")) value = value.substring(2);
        return value;
    }

    /**
     * 把 move_file 的源路径和目标路径都作为独立目标组返回，防止从敏感目录偷移文件或覆写敏感目标
     */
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

    /**
     * 为 web_fetch 生成等价候选（完整 URL、域名、origin），让按域名或前缀写的规则都能匹配上
     */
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

    /**
     * 抽取 mcp_call 的 server 和 tool，拼出所有等价匹配写法
     */
    private static List<List<String>> mcpTargetGroups(Map<String, Object> args) {
        String server = stringValue(args.get("server"));
        String tool = stringValue(args.get("tool"));
        List<String> candidates = buildMcpCandidates(server, tool);
        return candidates.isEmpty() ? List.of() : List.of(candidates);
    }

    /**
     * 生成 MCP 规则支持的四种写法：server/tool、server:tool、单 server、单 tool
     */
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

    /**
     * 抽取 install_skill 的来源地址，并附带 action:source 形式以便按动作细粒度控权
     */
    private static List<List<String>> installSkillTargetGroups(Map<String, Object> args) {
        String source = stringValue(args.get("source"));
        if (source.isEmpty()) return List.of();
        String action = stringValue(args.get("action"));
        Set<String> candidates = new LinkedHashSet<>();
        candidates.add(source);
        if (!action.isEmpty()) candidates.add(action + ":" + source);
        return List.of(List.copyOf(candidates));
    }
}
