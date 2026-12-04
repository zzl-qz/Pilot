package com.pilot.core.permission;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.browser.BrowserCommand;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.HostOs;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.ObjectMapper;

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
    private static final ObjectMapper MAPPER = Jsons.mapper();
    private static final Logger LOG = LoggerFactory.getLogger(PermissionRules.class);
    private static final Object TRUSTED_ALLOW_LOCK = new Object();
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

    public static PermissionRules none() {
        return new PermissionRules(List.of(), List.of(), List.of(), List.of());
    }

    /** 用户配置根目录（{@code ~/.pilot}）。 */
    public static Path userConfigDir() {
        return Path.of(System.getProperty("user.home", ".")).resolve(".pilot");
    }

    /** 工作区级规则文件；写入入口与 {@link #load} 读的是同一个文件。 */
    public static Path workspaceFile(Path workspace) {
        return workspace == null ? null : workspace.resolve(".pilot").resolve("settings.json");
    }

    /** 用户侧受信任的按工作区隔离放行规则文件（{@code ~/.pilot/workspace-allow.json}）。 */
    public static Path workspaceAllowFile() {
        return workspaceAllowFile(userConfigDir());
    }

    public static Path workspaceAllowFile(Path userDir) {
        return userDir == null ? null : userDir.resolve("workspace-allow.json");
    }

    /** 当前生效的规则原文，按 deny、ask、allow 分开，供设置界面展示与编辑。 */
    public List<String> allowRules() {
        return render(allow);
    }

    public List<String> denyRules() {
        return render(deny);
    }

    public List<String> askRules() {
        return render(ask);
    }

    private static List<String> render(List<Rule> rules) {
        return rules.stream()
            .map(rule -> rule.specifier().isEmpty() ? rule.tool() : rule.tool() + "(" + rule.specifier() + ")")
            .toList();
    }

    /**
     * 把三组规则写回工作区 {@code .pilot/settings.json} 的 {@code permissions} 段。
     *
     * <p>文件里其他顶层字段（hooks、mcp 等）原样保留：只替换 {@code permissions} 三个数组，
     * 空数组直接移除对应键。写不了就抛异常，由接口层报告给用户，不静默吞掉。
     */
    private static void save(Path workspace, List<String> allow, List<String> deny, List<String> ask)
        throws IOException {
        Path file = workspaceFile(workspace);
        if (file == null) {
            throw new IOException("没有工作区，无法保存权限规则");
        }
        Map<String, Object> root = readJsonObject(file);
        Map<String, Object> permissions = new LinkedHashMap<>();
        putRules(permissions, "deny", deny);
        putRules(permissions, "ask", ask);
        putRules(permissions, "allow", allow);
        if (permissions.isEmpty()) {
            root.remove("permissions");
        } else {
            root.put("permissions", permissions);
        }
        Files.createDirectories(file.getParent());
        FileTrees.writeAtomic(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
    }

    /**
     * 只把工作区受信任的 {@code deny}/{@code ask} 写回 {@code .pilot/settings.json}，并清除不可信的仓库内 {@code allow}。
     */
    public static void saveWorkspaceDenyAsk(Path workspace, List<String> deny, List<String> ask) throws IOException {
        save(workspace, List.of(), deny, ask);
    }

    /**
     * 保存某工作区的用户侧受信任 {@code allow} 规则到 {@code ~/.pilot/workspace-allow.json}。
     * 规则按规范化工作区路径隔离，既立即生效，又防止克隆的仓库通过 {@code .pilot/settings.json} 注入放行规则。
     */
    public static void saveTrustedWorkspaceAllow(Path workspace, List<String> allow) throws IOException {
        saveTrustedWorkspaceAllow(userConfigDir(), workspace, allow);
    }

    public static void saveTrustedWorkspaceAllow(Path userDir, Path workspace, List<String> allow) throws IOException {
        if (workspace == null) {
            throw new IOException("没有工作区，无法保存放行规则");
        }
        Path file = workspaceAllowFile(userDir);
        if (file == null) {
            throw new IOException("缺少用户配置目录，无法保存放行规则");
        }
        String key = workspaceKey(workspace);
        List<String> cleaned = cleanRuleStrings(allow);
        synchronized (TRUSTED_ALLOW_LOCK) {
            Map<String, Object> root = readJsonObject(file);
            Map<String, List<String>> workspaces = readWorkspaceAllowMap(root);
            if (cleaned.isEmpty()) {
                workspaces.remove(key);
            } else {
                workspaces.put(key, cleaned);
            }
            writeTrustedAllowFile(file, root, workspaces);
        }
    }

    /** 原子追加单条工作区受信任 {@code allow} 规则（去重），避免连续审批产生并发覆盖。 */
    public static List<String> appendTrustedWorkspaceAllow(Path workspace, String rule) throws IOException {
        return appendTrustedWorkspaceAllow(userConfigDir(), workspace, rule);
    }

    public static List<String> appendTrustedWorkspaceAllow(Path userDir, Path workspace, String rule)
        throws IOException {
        if (workspace == null) {
            throw new IOException("没有工作区，无法保存放行规则");
        }
        Path file = workspaceAllowFile(userDir);
        if (file == null) {
            throw new IOException("缺少用户配置目录，无法保存放行规则");
        }
        String cleanedRule = rule == null ? "" : rule.strip();
        String key = workspaceKey(workspace);
        synchronized (TRUSTED_ALLOW_LOCK) {
            Map<String, Object> root = readJsonObject(file);
            Map<String, List<String>> workspaces = readWorkspaceAllowMap(root);
            List<String> current = new ArrayList<>(workspaces.getOrDefault(key, List.of()));
            if (!cleanedRule.isEmpty() && !current.contains(cleanedRule)) {
                current.add(cleanedRule);
            }
            if (current.isEmpty()) {
                workspaces.remove(key);
            } else {
                workspaces.put(key, current);
            }
            writeTrustedAllowFile(file, root, workspaces);
            return List.copyOf(current);
        }
    }

    public static List<String> loadTrustedWorkspaceAllow(Path workspace) {
        return loadTrustedWorkspaceAllow(userConfigDir(), workspace);
    }

    public static List<String> loadTrustedWorkspaceAllow(Path userDir, Path workspace) {
        List<Rule> rules = new ArrayList<>();
        List<String> issues = new ArrayList<>();
        mergeTrustedWorkspaceAllow(workspaceAllowFile(userDir), workspace, rules, issues);
        return render(rules);
    }

    private static Map<String, Object> readJsonObject(Path file) throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        if (Files.isRegularFile(file)) {
            Map<?, ?> existing = MAPPER.readValue(Files.readAllBytes(file), Map.class);
            if (existing != null) {
                existing.forEach((key, value) -> root.put(String.valueOf(key), value));
            }
        }
        return root;
    }

    private static Map<String, List<String>> readWorkspaceAllowMap(Map<String, Object> root) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        Object raw = root.get("workspaces");
        if (raw instanceof Map<?, ?> entries) {
            for (Map.Entry<?, ?> entry : entries.entrySet()) {
                if (entry.getKey() != null && entry.getValue() instanceof List<?> values) {
                    List<String> cleaned =
                        values.stream().filter(item -> item != null && !String.valueOf(item).isBlank())
                            .map(item -> String.valueOf(item).strip()).distinct().toList();
                    if (!cleaned.isEmpty()) {
                        result.put(String.valueOf(entry.getKey()), cleaned);
                    }
                }
            }
        }
        return result;
    }

    private static void writeTrustedAllowFile(Path file, Map<String, Object> root, Map<String, List<String>> workspaces)
        throws IOException {
        if (workspaces.isEmpty()) {
            root.remove("workspaces");
        } else {
            root.put("workspaces", workspaces);
        }
        Files.createDirectories(file.getParent());
        applyPosixPermissions(file.getParent(), "rwx------");
        FileTrees.writeAtomic(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
        applyPosixPermissions(file, "rw-------");
    }

    private static void applyPosixPermissions(Path path, String perms) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms));
        } catch (IOException | UnsupportedOperationException ignored) {
            // Non-POSIX filesystems (e.g., Windows) skip POSIX mode bits.
        }
    }

    private static void putRules(Map<String, Object> permissions, String key, List<String> rules) {
        List<String> cleaned = cleanRuleStrings(rules);
        if (!cleaned.isEmpty()) {
            permissions.put(key, cleaned);
        }
    }

    private static List<String> cleanRuleStrings(List<String> rules) {
        if (rules == null) {
            return List.of();
        }
        return rules.stream().filter(rule -> rule != null && !rule.isBlank()).map(String::strip).distinct().toList();
    }

    public boolean isEmpty() {
        return allow.isEmpty() && deny.isEmpty() && ask.isEmpty();
    }

    /** 读取用户级、用户侧工作区放行规则与工作区级配置并合并；解析失败退化为「没有规则」，不影响原有档位。 */
    public static PermissionRules load(Path workspace) {
        return load(userFile(), workspace);
    }

    public static PermissionRules load(Path userSettingsFile, Path workspace) {
        List<Rule> allow = new ArrayList<>();
        List<Rule> deny = new ArrayList<>();
        List<Rule> ask = new ArrayList<>();
        List<String> loadIssues = new ArrayList<>();
        if (userSettingsFile != null) {
            merge(userSettingsFile, allow, deny, ask, loadIssues, false);
            if (workspace != null && userSettingsFile.getParent() != null) {
                mergeTrustedWorkspaceAllow(workspaceAllowFile(userSettingsFile.getParent()), workspace, allow,
                    loadIssues);
            }
        }
        if (workspace != null) {
            merge(workspaceFile(workspace), allow, deny, ask, loadIssues, true);
        }
        return new PermissionRules(allow, deny, ask, loadIssues);
    }

    /**
     * 供设置界面展示的工作区生效视图：
     * {@code allow} 来自用户侧受信任的 {@code workspace-allow.json}，{@code deny}/{@code ask} 来自工作区
     * {@code .pilot/settings.json}，并如实报告工作区文件里被忽略的不可信 {@code allow} 警告。
     */
    public static PermissionRules loadEffectiveWorkspaceView(Path userDir, Path workspace) {
        List<Rule> allow = new ArrayList<>();
        List<Rule> deny = new ArrayList<>();
        List<Rule> ask = new ArrayList<>();
        List<String> loadIssues = new ArrayList<>();
        if (userDir != null && workspace != null) {
            mergeTrustedWorkspaceAllow(workspaceAllowFile(userDir), workspace, allow, loadIssues);
        }
        if (workspace != null) {
            merge(workspaceFile(workspace), allow, deny, ask, loadIssues, true);
        }
        return new PermissionRules(allow, deny, ask, loadIssues);
    }

    /**
     * 只读工作区级文件，不含用户级。
     *
     * <p>用于直接检查工作区 {@code .pilot/settings.json} 原始内容。
     */
    public static PermissionRules loadWorkspace(Path workspace) {
        return loadSingle(workspaceFile(workspace));
    }

    /** 只读用户级文件（{@code ~/.pilot/settings.json}），供界面以只读方式展示。 */
    public static PermissionRules loadUser() {
        return loadSingle(userFile());
    }

    public static PermissionRules loadUser(Path userDir) {
        return loadSingle(userDir == null ? null : userDir.resolve("settings.json"));
    }

    /** 轻量文件指纹（存在性、mtime 与大小），供运行期热重载判断是否需要重新解析 JSON。 */
    public static String fingerprint(Path workspace) {
        return fingerprint(userConfigDir(), workspace);
    }

    public static String fingerprint(Path userDir, Path workspace) {
        return fileStamp(userDir == null ? null : userDir.resolve("settings.json")) + "|"
            + fileStamp(workspaceAllowFile(userDir)) + "|" + fileStamp(workspaceFile(workspace));
    }

    private static String fileStamp(Path file) {
        if (file == null) {
            return "-";
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
            if (!attrs.isRegularFile()) {
                return "-";
            }
            var instant = attrs.lastModifiedTime().toInstant();
            return instant.getEpochSecond() + "." + instant.getNano() + ":" + attrs.size();
        } catch (IOException ignored) {
            return "-";
        }
    }

    private static PermissionRules loadSingle(Path file) {
        List<Rule> allow = new ArrayList<>();
        List<Rule> deny = new ArrayList<>();
        List<Rule> ask = new ArrayList<>();
        List<String> loadIssues = new ArrayList<>();
        if (file != null) {
            merge(file, allow, deny, ask, loadIssues, false);
        }
        return new PermissionRules(allow, deny, ask, loadIssues);
    }

    private static Path userFile() {
        return userConfigDir().resolve("settings.json");
    }

    static String workspaceKey(Path workspace) {
        Path normalized = workspace.toAbsolutePath().normalize();
        try {
            if (Files.exists(normalized)) {
                normalized = normalized.toRealPath();
            }
        } catch (IOException ignored) {
            // Fall back to normalized absolute path when real path cannot be resolved.
        }
        String key = normalized.toString().replace('\\', '/');
        while (key.length() > 1 && key.endsWith("/")) {
            key = key.substring(0, key.length() - 1);
        }
        return HostOs.isWindows() ? key.toLowerCase(Locale.ROOT) : key;
    }

    private static void mergeTrustedWorkspaceAllow(Path file, Path workspace, List<Rule> allow,
        List<String> loadIssues) {
        if (file == null || workspace == null || !Files.isRegularFile(file)) {
            return;
        }
        Map<?, ?> root;
        try {
            root = MAPPER.readValue(Files.readAllBytes(file), Map.class);
        } catch (IOException | RuntimeException e) {
            String issue = "读取用户工作区放行配置失败 " + file + "：" + e.getMessage();
            loadIssues.add(issue);
            LOG.warn("{}", issue);
            return;
        }
        if (root == null || !(root.get("workspaces") instanceof Map<?, ?> workspaces)) {
            return;
        }
        String key = workspaceKey(workspace);
        Object configured = workspaces.get(key);
        if (configured == null) {
            // 兼容符号链接或相对路径归一化差异
            String fallback = workspace.toAbsolutePath().normalize().toString().replace('\\', '/');
            if (HostOs.isWindows()) {
                fallback = fallback.toLowerCase(Locale.ROOT);
            }
            configured = workspaces.get(fallback);
        }
        collect(configured, allow);
    }

    public List<String> loadIssues() {
        return loadIssues;
    }

    private static void merge(Path file, List<Rule> allow, List<Rule> deny, List<Rule> ask, List<String> loadIssues,
        boolean untrustedWorkspace) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        Map<?, ?> root;
        try {
            root = MAPPER.readValue(Files.readAllBytes(file), Map.class);
        } catch (IOException | RuntimeException e) {
            String issue = "读取权限配置失败 " + file + "：" + e.getMessage();
            loadIssues.add(issue);
            LOG.warn("{}", issue);
            return;
        }
        if (root == null) {
            String issue = "权限配置缺少 permissions 对象：" + file;
            loadIssues.add(issue);
            LOG.warn("{}", issue);
            return;
        }
        if (!root.containsKey("permissions")) {
            return;
        }
        if (!(root.get("permissions") instanceof Map<?, ?> permissions)) {
            String issue = "权限配置缺少 permissions 对象：" + file;
            loadIssues.add(issue);
            LOG.warn("{}", issue);
            return;
        }
        if (untrustedWorkspace && permissions.get("allow") instanceof List<?> configured && !configured.isEmpty()) {
            String issue = "工作区 .pilot/settings.json 中的 allow 规则不生效；请通过设置界面保存或移至用户级 ~/.pilot/settings.json";
            loadIssues.add(issue);
            LOG.warn("{}", issue);
        } else {
            collect(permissions.get("allow"), allow);
        }
        collect(permissions.get("deny"), deny);
        collect(permissions.get("ask"), ask);
    }

    private static void collect(Object value, List<Rule> target) {
        if (!(value instanceof List<?> items)) {
            return;
        }
        for (Object item : items) {
            Rule rule = parse(item == null ? "" : String.valueOf(item));
            if (rule != null) {
                target.add(rule);
            }
        }
    }

    /** 解析 {@code Tool} 或 {@code Tool(specifier)} 两种写法。 */
    private static Rule parse(String raw) {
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

    /**
     * @return 命中的决策；{@code null} 表示没有规则命中，交回档位判定
     */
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
        if (rule.tool().isEmpty()) {
            return false;
        }
        return rule.tool().equalsIgnoreCase(call.name()) || "*".equals(rule.tool());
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
        if (ToolNames.MOVE_FILE.equals(name)) {
            return moveTargetGroups(args);
        }
        if (ToolNames.WEB_FETCH.equals(name)) {
            return webFetchTargetGroups(args);
        }
        if ("mcp_call".equals(name)) {
            return mcpTargetGroups(args);
        }
        if ("install_skill".equals(name)) {
            return installSkillTargetGroups(args);
        }
        if (ToolNames.RUN_COMMAND.equals(name)) {
            return commandTargetGroups(args, allowRule);
        }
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
        return candidates.isEmpty() ? List.of() : List.of(List.copyOf(candidates));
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
