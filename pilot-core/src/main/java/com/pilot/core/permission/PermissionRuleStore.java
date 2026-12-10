package com.pilot.core.permission;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.ObjectMapper;

/**
 * 权限规则的文件层：读取与保存工作区/用户级配置、按工作区隔离的受信任放行规则，以及热重载指纹。
 *
 * <p>只做 IO 与解析合并，不做任何放行/拒绝判断；判断在 {@link PermissionRules}。
 */
public final class PermissionRuleStore {
    private static final ObjectMapper MAPPER = Jsons.mapper();
    private static final Logger LOG = LoggerFactory.getLogger(PermissionRuleStore.class);
    private static final Object TRUSTED_ALLOW_LOCK = new Object();

    private PermissionRuleStore() {
    }

    /** 用户配置根目录（{@code ~/.pilot}）。 */
    public static Path userConfigDir() {
        return Path.of(System.getProperty("user.home", ".")).resolve(".pilot");
    }

    /** 工作区级规则文件；写入入口与 {@link #load(Path)} 读的是同一个文件。 */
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

    private static void save(Path workspace, List<String> allow, List<String> deny, List<String> ask)
        throws IOException {
        Path file = Checks.isNotNull(workspaceFile(workspace), () -> new IOException("没有工作区，无法保存权限规则"));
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
        Checks.isNotNull(workspace, () -> new IOException("没有工作区，无法保存放行规则"));
        Path file = Checks.isNotNull(workspaceAllowFile(userDir), () -> new IOException("缺少用户配置目录，无法保存放行规则"));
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
        Checks.isNotNull(workspace, () -> new IOException("没有工作区，无法保存放行规则"));
        Path file = Checks.isNotNull(workspaceAllowFile(userDir), () -> new IOException("缺少用户配置目录，无法保存放行规则"));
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
        List<PermissionRules.Rule> rules = new ArrayList<>();
        List<String> issues = new ArrayList<>();
        mergeTrustedWorkspaceAllow(workspaceAllowFile(userDir), workspace, rules, issues);
        return PermissionRules.renderRules(rules);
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

    /** 读取用户级、用户侧工作区放行规则与工作区级配置并合并；解析失败退化为「没有规则」，不影响原有档位。 */
    public static PermissionRules load(Path workspace) {
        return load(userFile(), workspace);
    }

    public static PermissionRules load(Path userSettingsFile, Path workspace) {
        List<PermissionRules.Rule> allow = new ArrayList<>();
        List<PermissionRules.Rule> deny = new ArrayList<>();
        List<PermissionRules.Rule> ask = new ArrayList<>();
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
        return PermissionRules.of(allow, deny, ask, loadIssues);
    }

    /**
     * 供设置界面展示的工作区生效视图：
     * {@code allow} 来自用户侧受信任的 {@code workspace-allow.json}，{@code deny}/{@code ask} 来自工作区
     * {@code .pilot/settings.json}，并如实报告工作区文件里被忽略的不可信 {@code allow} 警告。
     */
    public static PermissionRules loadEffectiveWorkspaceView(Path userDir, Path workspace) {
        List<PermissionRules.Rule> allow = new ArrayList<>();
        List<PermissionRules.Rule> deny = new ArrayList<>();
        List<PermissionRules.Rule> ask = new ArrayList<>();
        List<String> loadIssues = new ArrayList<>();
        if (userDir != null && workspace != null) {
            mergeTrustedWorkspaceAllow(workspaceAllowFile(userDir), workspace, allow, loadIssues);
        }
        if (workspace != null) {
            merge(workspaceFile(workspace), allow, deny, ask, loadIssues, true);
        }
        return PermissionRules.of(allow, deny, ask, loadIssues);
    }

    /** 只读工作区级文件，不含用户级。 */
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

    /**
     * 按文件指纹缓存的规则读取器。
     *
     * <p>审批与工具在一次调用里会反复问同一条规则，每次读盘解析 JSON 没必要；
     * 用户在设置里改规则、或点了审批卡上的「记住」后文件指纹即变化，下一次取用立刻生效。
     */
    public static Supplier<PermissionRules> cachedRules(Path workspace) {
        return new Supplier<>() {
            private volatile String stamp = "";
            private volatile PermissionRules rules = PermissionRules.none();

            @Override
            public PermissionRules get() {
                String latest = fingerprint(workspace);
                if (latest.equals(stamp)) {
                    return rules;
                }
                synchronized (this) {
                    String again = fingerprint(workspace);
                    if (!again.equals(stamp)) {
                        rules = load(workspace);
                        stamp = again;
                    }
                    return rules;
                }
            }
        };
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
        List<PermissionRules.Rule> allow = new ArrayList<>();
        List<PermissionRules.Rule> deny = new ArrayList<>();
        List<PermissionRules.Rule> ask = new ArrayList<>();
        List<String> loadIssues = new ArrayList<>();
        if (file != null) {
            merge(file, allow, deny, ask, loadIssues, false);
        }
        return PermissionRules.of(allow, deny, ask, loadIssues);
    }

    private static Path userFile() {
        return userConfigDir().resolve("settings.json");
    }

    public static String workspaceKey(Path workspace) {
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

    private static void mergeTrustedWorkspaceAllow(Path file, Path workspace, List<PermissionRules.Rule> allow,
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

    private static void merge(Path file, List<PermissionRules.Rule> allow, List<PermissionRules.Rule> deny,
        List<PermissionRules.Rule> ask, List<String> loadIssues, boolean untrustedWorkspace) {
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

    private static void collect(Object value, List<PermissionRules.Rule> target) {
        if (!(value instanceof List<?> items)) {
            return;
        }
        for (Object item : items) {
            PermissionRules.Rule rule = PermissionRules.parse(item == null ? "" : String.valueOf(item));
            if (rule != null) {
                target.add(rule);
            }
        }
    }
}
