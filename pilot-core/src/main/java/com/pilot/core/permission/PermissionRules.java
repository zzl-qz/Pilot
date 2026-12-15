package com.pilot.core.permission;

import java.net.URI;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.pilot.core.browser.BrowserCommand;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;

/**
 * 细粒度权限规则，格式与 Claude Code / Codex 的 settings 一致：
 *
 * <pre>{@code
 * {
 *   "permissions": {
 *     "deny":  ["run_command(rm -rf:*)", "read_file(.env)"],
 *     "ask":   ["edit_file(docs/*.md)"],
 *     "allow": ["run_command(mvn test:*)", "edit_file(src/**)", "read_file"]
 *   }
 * }
 * }</pre>
 *
 * <p>判定顺序为 deny、ask、allow；都没有命中时交回档位（READ_ONLY/ASK/AUTO_EDIT/AUTO）。
 * 仓库内 {@code .pilot/settings.json} 中的 {@code allow} 不可信会被忽略；
 * 用户通过界面记住的工作区放行规则保存在用户目录 {@code ~/.pilot/workspace-allow.json} 中并按工作区隔离。
 */
public final class PermissionRules {
    private static final Set<String> POSIX_SHELLS = Set.of("sh", "bash", "zsh", "dash", "ksh", "fish");
    private static final Set<String> POWERSHELLS = Set.of("powershell", "pwsh");
    private static final int MAX_UNWRAP_DEPTH = 4;

    /** @param tool 工具名；为空表示任意工具 */
    public record Rule(String tool, String specifier) {
    }

    private final List<Rule> allow;
    private final List<Rule> deny;
    private final List<Rule> ask;
    private final List<String> loadIssues;

    private PermissionRules(List<Rule> allow, List<Rule> deny, List<Rule> ask, List<String> loadIssues) {
        this.allow = List.copyOf(allow);
        this.deny = List.copyOf(deny);
        this.ask = List.copyOf(ask);
        this.loadIssues = List.copyOf(loadIssues);
    }

    /** 供文件层在解析合并后构造；规则本身不可变。 */
    static PermissionRules of(List<Rule> allow, List<Rule> deny, List<Rule> ask, List<String> loadIssues) {
        return new PermissionRules(allow, deny, ask, loadIssues);
    }

    public static PermissionRules none() {
        return new PermissionRules(List.of(), List.of(), List.of(), List.of());
    }

    /** 仅由内存放行规则构造规则集（供会话级临时允许记忆复用同一套路径/命令匹配与防注入逻辑）。 */
    public static PermissionRules allowOnly(List<String> rawAllowRules) {
        if (rawAllowRules == null || rawAllowRules.isEmpty()) {
            return none();
        }
        List<Rule> parsed = new ArrayList<>();
        for (String raw : rawAllowRules) {
            Rule rule = parse(raw);
            if (rule != null) {
                parsed.add(rule);
            }
        }
        return parsed.isEmpty() ? none() : new PermissionRules(parsed, List.of(), List.of(), List.of());
    }

    /** 当前生效的规则原文，按 deny、ask、allow 分开，供设置界面展示与编辑。 */
    public List<String> allowRules() {
        return renderRules(allow);
    }

    public List<String> denyRules() {
        return renderRules(deny);
    }

    public List<String> askRules() {
        return renderRules(ask);
    }

    /** 原生联网由服务商直接执行。存在任意参数限制或审批要求时必须改走本地逐调用鉴权。 */
    public boolean requiresLocalGate(String toolName) {
        return Stream.concat(deny.stream(), ask.stream()).anyMatch(rule -> toolNameMatches(rule.tool(), toolName));
    }

    static List<String> renderRules(List<Rule> rules) {
        return rules.stream()
            .map(rule -> rule.specifier().isEmpty() ? rule.tool() : rule.tool() + "(" + rule.specifier() + ")")
            .toList();
    }

    public boolean isEmpty() {
        return allow.isEmpty() && deny.isEmpty() && ask.isEmpty();
    }

    public List<String> loadIssues() {
        return loadIssues;
    }

    /** 解析 {@code Tool} 或 {@code Tool(specifier)} 两种写法。 */
    static Rule parse(String raw) {
        String text = raw == null ? "" : raw.strip();
        if (text.isEmpty()) {
            return null;
        }
        int open = text.indexOf('(');
        if (open < 0 || !text.endsWith(")")) {
            return new Rule(text, "");
        }
        String tool = text.substring(0, open).strip();
        String specifier = text.substring(open + 1, text.length() - 1).strip();
        if (tool.isEmpty()) {
            return null;
        }
        return new Rule(tool, specifier);
    }

    public PermissionResult evaluate(ToolCall call) {
        if (isEmpty() || call == null) {
            return null;
        }
        if (matches(deny, call, false)) {
            return PermissionResult.deny("命中 deny 规则：" + describe(deny, call));
        }
        if (matches(ask, call, false)) {
            return PermissionResult.ask("命中 ask 规则：" + describe(ask, call));
        }
        if (matches(allow, call, true)) {
            return PermissionResult.allow();
        }
        return null;
    }

    /**
     * 用户是否显式为「这个浏览器动作 + 这个站点」记住了授权。
     *
     * <p>只认带动作前缀的规则，例如 {@code browser(evaluate:https://example.com)}。
     * 通用的 {@code browser(https://example.com)} 只放行普通页面操作，不会顺带把页面脚本变成免审批——
     * 那一步必须由用户在审批卡上单独点「记住」，否则等于悄悄放宽了原有规则的含义。
     *
     * @param action 浏览器动作，如 {@code evaluate}
     * @param args   本次调用的参数（需要含 {@code url} 或 {@code expected_url}）
     */
    public boolean allowsBrowserAction(String action, Map<String, Object> args) {
        String wanted = action == null ? "" : action.strip().toLowerCase(Locale.ROOT);
        if (wanted.isEmpty() || allow.isEmpty() || args == null) {
            return false;
        }
        Map<String, Object> scoped = new LinkedHashMap<>(args);
        scoped.put("action", wanted);
        ToolCall call = new ToolCall("browser-trust-check", ToolNames.BROWSER, scoped);
        String prefix = wanted + ":";
        for (Rule rule : allow) {
            if (toolMatches(rule, call) && rule.specifier().strip().toLowerCase(Locale.ROOT).startsWith(prefix)
                && browserMatches(rule.specifier(), call)) {
                return true;
            }
        }
        return false;
    }

    /** 检查用户权限规则中是否已为指定外网主机配置了通用站点放行规则（如 {@code browser(example.com)} 或 {@code browser(https://example.com)}）。 */
    public boolean allowsBrowserDomain(String host) {
        String normalized = host == null ? "" : host.strip().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty() || allow.isEmpty()) {
            return false;
        }
        String probeUrl = "https://" + normalized + "/";
        for (Rule rule : allow) {
            if (!ToolNames.BROWSER.equalsIgnoreCase(rule.tool()) && !"*".equals(rule.tool())) {
                continue;
            }
            String spec = rule.specifier() == null ? "" : rule.specifier().strip().toLowerCase(Locale.ROOT);
            if (spec.isEmpty() || (!spec.startsWith("http://") && !spec.startsWith("https://") && spec.contains(":"))) {
                continue;
            }
            if (siteMatches(spec, probeUrl)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matches(List<Rule> rules, ToolCall call, boolean allowRules) {
        if (rules.isEmpty()) {
            return false;
        }
        if (!allowRules) {
            for (Rule rule : rules) {
                if (ruleMatchesAnyTarget(rule, call, false)) {
                    return true;
                }
            }
            return false;
        }
        // allow 规则：裸工具规则直接放行；多目标工具（apply_patch/move_file）必须所有目标都命中至少一条 allow 规则
        for (Rule rule : rules) {
            if (toolMatches(rule, call) && rule.specifier().isEmpty()) {
                return true;
            }
        }
        if (ToolNames.BROWSER.equalsIgnoreCase(call.name())) {
            for (Rule rule : rules) {
                if (toolMatches(rule, call) && browserMatches(rule.specifier(), call)) {
                    return true;
                }
            }
            return false;
        }
        List<List<String>> groups = targetGroups(call, true);
        if (groups.isEmpty()) {
            return false;
        }
        boolean command = ToolNames.RUN_COMMAND.equalsIgnoreCase(call.name());
        for (List<String> group : groups) {
            boolean groupAllowed = false;
            for (Rule rule : rules) {
                if (!toolMatches(rule, call) || rule.specifier().isEmpty()) {
                    continue;
                }
                if (groupMatchesSpecifier(rule.specifier(), group, command, true)) {
                    groupAllowed = true;
                    break;
                }
            }
            if (!groupAllowed) {
                return false;
            }
        }
        return true;
    }

    private static String describe(List<Rule> rules, ToolCall call) {
        for (Rule rule : rules) {
            if (ruleMatchesAnyTarget(rule, call, false)) {
                return rule.specifier().isEmpty() ? rule.tool() : rule.tool() + "(" + rule.specifier() + ")";
            }
        }
        return "";
    }

    private static boolean toolMatches(Rule rule, ToolCall call) {
        return call != null && toolNameMatches(rule.tool(), call.name());
    }

    private static boolean toolNameMatches(String ruleTool, String callName) {
        if (ruleTool == null || ruleTool.isEmpty() || callName == null || callName.isEmpty()) {
            return false;
        }
        if ("*".equals(ruleTool) || ruleTool.equalsIgnoreCase(callName)) {
            return true;
        }
        if ("mcp_call".equalsIgnoreCase(ruleTool) && isNativeMcpTool(callName)) {
            return true;
        }
        return ruleTool.indexOf('*') >= 0 && glob(ruleTool).matcher(callName).matches();
    }

    private static boolean isNativeMcpTool(String toolName) {
        if (toolName == null) {
            return false;
        }
        String trimmed = toolName.strip();
        return trimmed.length() > 5 && trimmed.regionMatches(true, 0, "mcp__", 0, 5);
    }

    private static boolean ruleMatchesAnyTarget(Rule rule, ToolCall call, boolean allowRule) {
        if (!toolMatches(rule, call)) {
            return false;
        }
        if (rule.specifier().isEmpty()) {
            return true;
        }
        if (ToolNames.BROWSER.equalsIgnoreCase(call.name())) {
            return browserMatches(rule.specifier(), call);
        }
        if (isNativeMcpTool(call.name())) {
            return matchesNativeMcpRule(rule, call, allowRule);
        }
        List<List<String>> groups = targetGroups(call, allowRule);
        if (groups.isEmpty()) {
            return false;
        }
        boolean command = ToolNames.RUN_COMMAND.equalsIgnoreCase(call.name());
        for (List<String> group : groups) {
            if (groupMatchesSpecifier(rule.specifier(), group, command, allowRule)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesNativeMcpRule(Rule rule, ToolCall call, boolean allowRule) {
        List<List<String>> mcpGroups = nativeMcpTargetGroups(call.name());
        String specifier = rule.specifier();
        String sanitizedSpecifier = !allowRule ? sanitizeMcpSpecifier(specifier) : specifier;
        for (List<String> group : mcpGroups) {
            if (groupMatchesSpecifier(specifier, group, false, allowRule)) {
                return true;
            }
            if (!allowRule && !sanitizedSpecifier.equals(specifier)
                && groupMatchesSpecifier(sanitizedSpecifier, group, false, false)) {
                return true;
            }
        }
        if (!allowRule && !"mcp_call".equalsIgnoreCase(rule.tool())) {
            for (List<String> group : genericArgTargetGroups(call.args() == null ? Map.of() : call.args())) {
                if (groupMatchesSpecifier(specifier, group, false, false)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean groupMatchesSpecifier(String specifier, List<String> candidates, boolean command,
        boolean allowRule) {
        for (String target : candidates) {
            if (command && allowRule && hasCommandControl(target)) {
                continue;
            }
            if (command ? commandMatches(specifier, target) : globMatches(specifier, target)) {
                return true;
            }
        }
        return false;
    }

    private static boolean browserMatches(String specifier, ToolCall call) {
        String spec = specifier == null ? "" : specifier.strip().toLowerCase(Locale.ROOT);
        if (spec.isEmpty()) {
            return false;
        }
        Map<String, Object> args = call.args() == null ? Map.of() : call.args();
        String requiredAction = "";
        String siteSpec = spec;
        if (!spec.startsWith("http://") && !spec.startsWith("https://")) {
            int colon = spec.indexOf(':');
            if (colon > 0 && spec.substring(0, colon).matches("[a-z_]+")) {
                requiredAction = spec.substring(0, colon);
                siteSpec = spec.substring(colon + 1).strip();
            }
        }
        if (!requiredAction.isEmpty()) {
            Object rawAction = args.get("action");
            String actualAction = rawAction == null ? "" : String.valueOf(rawAction).strip().toLowerCase(Locale.ROOT);
            if (!requiredAction.equals(actualAction)) {
                return false;
            }
            if (siteSpec.isEmpty()) {
                return true;
            }
        }
        for (String url : browserUrls(args)) {
            if (siteMatches(siteSpec, url)) {
                return true;
            }
        }
        return false;
    }

    private static boolean siteMatches(String siteSpec, String rawUrl) {
        String origin = BrowserCommand.originOf(rawUrl);
        if (origin == null) {
            return false;
        }
        String host = URI.create(origin).getHost();
        if (host == null) {
            return false;
        }
        host = host.toLowerCase(Locale.ROOT);
        if (BrowserCommand.isLoopbackHost(host)) {
            String expectedOrigin = BrowserCommand.originOf(siteSpec);
            return expectedOrigin != null && expectedOrigin.equals(origin);
        }
        String expectedOrigin = BrowserCommand.originOf(siteSpec);
        if (expectedOrigin != null) {
            return expectedOrigin.equals(origin);
        }
        if (!siteSpec.contains("://") && !siteSpec.contains("/")) {
            if (siteSpec.startsWith("*.")) {
                String base = siteSpec.substring(2);
                return !base.isEmpty() && (host.equals(base) || host.endsWith("." + base));
            }
            return host.equals(siteSpec) || globMatches(siteSpec, host);
        }
        return globMatches(siteSpec, origin);
    }

    private static List<String> browserUrls(Map<String, Object> args) {
        List<String> urls = new ArrayList<>();
        for (String key : List.of("expected_url", "url")) {
            Object value = args.get(key);
            if (value instanceof String text && !text.isBlank()) {
                urls.add(text.strip());
            }
        }
        return urls;
    }

    /**
     * 按逻辑目标分组收集匹配候选：每个外层元素代表一个独立目标（例如 {@code move_file} 的源与目标路径、
     * {@code apply_patch} 的每个变更文件），内层列表为该目标的等价表示形式。
     */
    private static List<List<String>> targetGroups(ToolCall call, boolean allowRule) {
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
        if (isNativeMcpTool(name)) {
            return nativeMcpTargetGroups(call.name());
        }
        if ("install_skill".equals(name)) {
            return installSkillTargetGroups(args);
        }
        if (ToolNames.RUN_COMMAND.equals(name)) {
            return commandTargetGroups(args, allowRule);
        }
        return genericArgTargetGroups(args);
    }

    private static List<List<String>> genericArgTargetGroups(Map<String, Object> args) {
        List<List<String>> groups = new ArrayList<>();
        for (String key : List.of("path", "file_path", "filePath", "command", "pattern", "target")) {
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
        // ArgsBinder.convertList 会把标量 String 宽容包装成单元素 List，权限匹配必须覆盖同一形态。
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
        for (String prefix : List.of("*** Add File: ", "*** Update File: ", "*** Delete File: ", "*** Move to: ")) {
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
        for (String key : List.of("source", "from", "destination", "to", "target")) {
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
            String origin = BrowserCommand.originOf(raw);
            if (origin != null) {
                candidates.add(origin);
            }
        } catch (IllegalArgumentException ignored) {
            // Keep raw string candidate.
        }
        return List.of(List.copyOf(candidates));
    }

    private static List<List<String>> mcpTargetGroups(Map<String, Object> args) {
        String server = stringValue(args.get("server"));
        String tool = stringValue(args.get("tool"));
        return buildMcpCandidates(server, tool).isEmpty() ? List.of() : List.of(buildMcpCandidates(server, tool));
    }

    /**
     * 将 {@code McpNativeToolAdapter} 生成的 {@code mcp__<server>__<tool>} 还原为等价的 {@code mcp_call} 目标组。
     * 若 server/tool 自身含双下划线导致切分存在多义性，枚举全部合法切分并按组返回：
     * {@code deny/ask} 任一组命中即拦截，{@code allow} 须全部切分均获放行（fail-closed）。
     */
    private static List<List<String>> nativeMcpTargetGroups(String rawToolName) {
        if (!isNativeMcpTool(rawToolName)) {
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

    private static String sanitizeMcpSpecifier(String specifier) {
        if (specifier == null || specifier.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(specifier.length());
        for (int i = 0; i < specifier.length(); i++) {
            char ch = specifier.charAt(i);
            boolean keep = (ch >= 'A' && ch <= 'Z') || (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9') || ch == '_'
                || ch == '-' || ch == '/' || ch == ':' || ch == '*' || ch == '?';
            out.append(keep ? ch : '_');
        }
        return out.toString();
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

    private static List<List<String>> commandTargetGroups(Map<String, Object> args, boolean allowRule) {
        String command = stringValue(args.get("command"));
        if (command.isEmpty()) {
            return List.of();
        }
        if (allowRule) {
            return List.of(List.of(command));
        }
        Set<String> candidates = new LinkedHashSet<>();
        collectCommandCandidates(command, 0, candidates);
        return List.of(List.copyOf(candidates));
    }

    private static void collectCommandCandidates(String command, int depth, Set<String> out) {
        if (command == null || command.isBlank() || depth > MAX_UNWRAP_DEPTH) {
            return;
        }
        String trimmed = command.strip();
        out.add(trimmed);
        for (String segment : splitShellSegments(trimmed)) {
            String seg = segment.strip();
            if (seg.isEmpty()) {
                continue;
            }
            out.add(seg);
            String withoutEnv = stripLeadingEnv(seg);
            if (!withoutEnv.isEmpty()) {
                out.add(withoutEnv);
                String normalizedExe = normalizeLeadingExecutable(withoutEnv);
                if (!normalizedExe.isEmpty()) {
                    out.add(normalizedExe);
                }
                String unwrapped = unwrapInlineShell(withoutEnv);
                if (unwrapped != null && !unwrapped.isBlank()) {
                    collectCommandCandidates(unwrapped, depth + 1, out);
                }
            }
        }
    }

    private static List<String> splitShellSegments(String command) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
                continue;
            }
            if (c == '\\' && quote != '\'') {
                current.append(c);
                escaped = true;
                continue;
            }
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                }
                current.append(c);
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                current.append(c);
                continue;
            }
            if (c == ';' || c == '\n' || c == '\r') {
                flushSegment(segments, current);
                continue;
            }
            if ((c == '&' || c == '|') && i + 1 < command.length() && command.charAt(i + 1) == c) {
                flushSegment(segments, current);
                i++;
                continue;
            }
            if (c == '|') {
                flushSegment(segments, current);
                continue;
            }
            current.append(c);
        }
        flushSegment(segments, current);
        return segments;
    }

    private static void flushSegment(List<String> segments, StringBuilder current) {
        String text = current.toString().strip();
        if (!text.isEmpty()) {
            segments.add(text);
        }
        current.setLength(0);
    }

    private static String stripLeadingEnv(String segment) {
        List<String> tokens = tokenizeShell(segment);
        int idx = 0;
        while (idx < tokens.size()) {
            String token = tokens.get(idx);
            if ("env".equals(leafExecutable(token))) {
                idx++;
                while (idx < tokens.size() && tokens.get(idx).startsWith("-")) {
                    idx++;
                }
                continue;
            }
            int eq = token.indexOf('=');
            if (eq > 0 && token.substring(0, eq).matches("[A-Za-z_][A-Za-z0-9_]*")) {
                idx++;
                continue;
            }
            break;
        }
        if (idx == 0) {
            return segment;
        }
        if (idx >= tokens.size()) {
            return "";
        }
        return String.join(" ", tokens.subList(idx, tokens.size()));
    }

    private static String normalizeLeadingExecutable(String segment) {
        List<String> tokens = tokenizeShell(segment);
        if (tokens.isEmpty()) {
            return segment;
        }
        String leaf = leafExecutable(tokens.getFirst());
        if (leaf.equals(tokens.getFirst())) {
            return segment;
        }
        List<String> rebuilt = new ArrayList<>(tokens.size());
        rebuilt.add(leaf);
        rebuilt.addAll(tokens.subList(1, tokens.size()));
        return String.join(" ", rebuilt);
    }

    private static String unwrapInlineShell(String segment) {
        List<String> tokens = tokenizeShell(segment);
        if (tokens.size() < 3) {
            return null;
        }
        String exe = leafExecutable(tokens.getFirst());
        if (POSIX_SHELLS.contains(exe)) {
            for (int i = 1; i + 1 < tokens.size(); i++) {
                String flag = tokens.get(i);
                if (flag.equals("-c") || (flag.startsWith("-") && !flag.startsWith("--") && flag.contains("c"))) {
                    return tokens.get(i + 1);
                }
            }
        } else if ("cmd".equals(exe)) {
            for (int i = 1; i + 1 < tokens.size(); i++) {
                String flag = tokens.get(i).toLowerCase(Locale.ROOT);
                if (flag.equals("/c") || flag.equals("/k")) {
                    return String.join(" ", tokens.subList(i + 1, tokens.size()));
                }
            }
        } else if (POWERSHELLS.contains(exe)) {
            for (int i = 1; i + 1 < tokens.size(); i++) {
                String flag = tokens.get(i).toLowerCase(Locale.ROOT);
                if (flag.equals("-c") || flag.equals("-command") || flag.equals("/c")) {
                    return String.join(" ", tokens.subList(i + 1, tokens.size()));
                }
            }
        }
        return null;
    }

    private static List<String> tokenizeShell(String command) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (escaped) {
                current.append(c);
                escaped = false;
                continue;
            }
            if (c == '\\' && quote != '\'') {
                escaped = true;
                continue;
            }
            if (quote != 0) {
                if (c == quote) {
                    quote = 0;
                } else {
                    current.append(c);
                }
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
                continue;
            }
            if (Character.isWhitespace(c)) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
                continue;
            }
            current.append(c);
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    private static String leafExecutable(String raw) {
        String normalized = raw.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        String base = slash >= 0 && slash + 1 < normalized.length() ? normalized.substring(slash + 1) : normalized;
        String lower = base.toLowerCase(Locale.ROOT);
        for (String suffix : List.of(".exe", ".cmd", ".bat")) {
            if (lower.endsWith(suffix) && lower.length() > suffix.length()) {
                return lower.substring(0, lower.length() - suffix.length());
            }
        }
        return lower;
    }

    private static String stringValue(Object raw) {
        return raw instanceof String text ? text.strip() : "";
    }

    /** 命令规则：{@code mvn test:*} 表示前缀，含 {@code *} 时按通配，否则要求完全相同。 */
    private static boolean commandMatches(String specifier, String command) {
        String normalized = command.strip().replace('\\', '/');
        if (specifier.endsWith(":*")) {
            String prefix = specifier.substring(0, specifier.length() - 2).strip().replace('\\', '/');
            return normalized.equals(prefix) || normalized.startsWith(prefix + " ")
                || normalized.startsWith(prefix + "/");
        }
        if (specifier.indexOf('*') >= 0) {
            return glob(specifier).matcher(normalized).matches();
        }
        return normalized.equals(specifier.strip().replace('\\', '/'));
    }

    private static boolean hasCommandControl(String command) {
        return command.contains("&&") || command.contains("||") || command.contains(";") || command.contains("|")
            || command.contains("\n") || command.contains("\r") || command.contains("`") || command.contains("$(")
            || command.contains(">");
    }

    /** 路径规则：{@code *} 不跨目录，{@code **} 跨目录，分隔符统一按 {@code /} 比较。 */
    public static boolean globMatches(String specifier, String target) {
        String raw = target.strip().replace('\\', '/');
        String normalized = raw;
        if (!raw.contains("://")) {
            try {
                normalized = Path.of(raw).normalize().toString().replace('\\', '/');
            } catch (InvalidPathException exception) {
                normalized = raw;
            }
        }
        String pattern = specifier.strip().replace('\\', '/');
        while (pattern.startsWith("./")) {
            pattern = pattern.substring(2);
        }
        while (normalized.startsWith("./")) {
            normalized = normalized.substring(2);
        }
        return glob(pattern).matcher(normalized).matches();
    }

    private static Pattern glob(String pattern) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                if (i + 1 < pattern.length() && pattern.charAt(i + 1) == '*') {
                    if (i + 2 < pattern.length() && pattern.charAt(i + 2) == '/') {
                        regex.append("(?:.*/)?");
                        i += 2;
                    } else {
                        regex.append(".*");
                        i++;
                    }
                } else {
                    regex.append("[^/]*");
                }
            } else if (c == '?') {
                regex.append('.');
            } else if ("\\.[]{}()+-^$|".indexOf(c) >= 0) {
                regex.append('\\').append(c);
            } else {
                regex.append(c);
            }
        }
        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }

}
