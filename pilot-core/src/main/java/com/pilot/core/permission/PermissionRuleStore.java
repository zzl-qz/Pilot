package com.pilot.core.permission;

import com.pilot.core.permission.PermissionRules.Rule;
import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 权限规则文件层：负责工作区与用户级规则配置的读写、合并、热重载指纹与缓存
 * <p>
 * 仅承担 IO 与解析合并职责，不执行放行或拒绝裁决；裁决逻辑位于 {@link PermissionRules}，
 * 按工作区隔离的用户侧受信任放行存储委托给 {@link TrustedWorkspaceAllowStore}。
 */
@Slf4j
public final class PermissionRuleStore {

    static final ObjectMapper MAPPER = Jsons.mapper(); // 规则 JSON 序列化器

    private PermissionRuleStore() {
    }

    /**
     * 返回用户配置根目录（{@code ~/.pilot}）
     */
    public static Path userConfigDir() {
        return Path.of(System.getProperty("user.home", ".")).resolve(".pilot");
    }

    /**
     * 返回工作区级规则文件路径；写入入口与 {@link #load(Path)} 读取同一文件
     */
    public static Path workspaceFile(Path workspace) {
        return workspace == null ? null : workspace.resolve(".pilot").resolve("settings.json");
    }

    /**
     * 返回用户侧受信任的按工作区隔离放行规则文件（{@code ~/.pilot/workspace-allow.json}）
     */
    public static Path workspaceAllowFile() {
        return workspaceAllowFile(userConfigDir());
    }

    public static Path workspaceAllowFile(Path userDir) {
        return userDir == null ? null : userDir.resolve("workspace-allow.json");
    }

    /**
     * 只把工作区受信任的 {@code deny}/{@code ask} 写回 {@code .pilot/settings.json}，并清除仓库内不可信的 {@code allow}
     */
    public static void saveWorkspaceDenyAsk(Path workspace, List<String> deny, List<String> ask) throws IOException {
        save(workspace, List.of(), deny, ask);
    }

    /**
     * 保存某工作区的用户侧受信任 {@code allow} 规则到 {@code ~/.pilot/workspace-allow.json}
     */
    public static void saveTrustedWorkspaceAllow(Path workspace, List<String> allow) throws IOException {
        saveTrustedWorkspaceAllow(userConfigDir(), workspace, allow);
    }

    public static void saveTrustedWorkspaceAllow(Path userDir, Path workspace, List<String> allow) throws IOException {
        TrustedWorkspaceAllowStore.save(userDir, workspace, allow);
    }

    /**
     * 原子追加单条工作区受信任 {@code allow} 规则（去重），避免连续审批产生并发覆盖
     */
    public static List<String> appendTrustedWorkspaceAllow(Path workspace, String rule) throws IOException {
        return appendTrustedWorkspaceAllow(userConfigDir(), workspace, rule);
    }

    public static List<String> appendTrustedWorkspaceAllow(Path userDir, Path workspace, String rule)
            throws IOException {
        return TrustedWorkspaceAllowStore.append(userDir, workspace, rule);
    }

    public static List<String> loadTrustedWorkspaceAllow(Path workspace) {
        return loadTrustedWorkspaceAllow(userConfigDir(), workspace);
    }

    public static List<String> loadTrustedWorkspaceAllow(Path userDir, Path workspace) {
        List<Rule> rules = new ArrayList<>();
        List<String> issues = new ArrayList<>();
        TrustedWorkspaceAllowStore.merge(workspaceAllowFile(userDir), workspace, rules, issues);
        return PermissionRules.renderRules(rules);
    }

    /**
     * 读取用户级、用户侧工作区放行规则与工作区级配置并合并；解析失败时降级为空规则，不影响既有档位
     */
    public static PermissionRules load(Path workspace) {
        return load(userFile(), workspace);
    }

    public static PermissionRules load(Path userSettingsFile, Path workspace) {
        List<Rule> allow = new ArrayList<>();
        List<Rule> deny = new ArrayList<>();
        List<Rule> ask = new ArrayList<>();
        List<String> loadIssues = new ArrayList<>();
        mergeUserSettings(userSettingsFile, workspace, allow, deny, ask, loadIssues);
        if (workspace != null) {
            merge(workspaceFile(workspace), allow, deny, ask, loadIssues, true);
        }
        return PermissionRules.of(allow, deny, ask, loadIssues);
    }

    private static void mergeUserSettings(Path userSettingsFile, Path workspace, List<Rule> allow, List<Rule> deny,
            List<Rule> ask, List<String> loadIssues) {
        if (userSettingsFile == null) return;
        merge(userSettingsFile, allow, deny, ask, loadIssues, false);
        if (workspace != null && userSettingsFile.getParent() != null) {
            TrustedWorkspaceAllowStore.merge(workspaceAllowFile(userSettingsFile.getParent()), workspace, allow,
                    loadIssues);
        }
    }

    /**
     * 供设置界面展示的工作区生效视图：{@code allow} 来自用户侧受信任存储，{@code deny}/{@code ask} 来自工作区文件
     */
    public static PermissionRules loadEffectiveWorkspaceView(Path userDir, Path workspace) {
        List<Rule> allow = new ArrayList<>();
        List<Rule> deny = new ArrayList<>();
        List<Rule> ask = new ArrayList<>();
        List<String> loadIssues = new ArrayList<>();
        if (userDir != null && workspace != null) {
            TrustedWorkspaceAllowStore.merge(workspaceAllowFile(userDir), workspace, allow, loadIssues);
        }
        if (workspace != null) {
            merge(workspaceFile(workspace), allow, deny, ask, loadIssues, true);
        }
        return PermissionRules.of(allow, deny, ask, loadIssues);
    }

    /**
     * 只读工作区级规则文件，不含用户级配置
     */
    public static PermissionRules loadWorkspace(Path workspace) {
        return loadSingle(workspaceFile(workspace));
    }

    /**
     * 只读用户级规则文件（{@code ~/.pilot/settings.json}），供界面以只读方式展示
     */
    public static PermissionRules loadUser() {
        return loadSingle(userFile());
    }

    public static PermissionRules loadUser(Path userDir) {
        return loadSingle(userDir == null ? null : userDir.resolve("settings.json"));
    }

    /**
     * 生成轻量文件指纹（存在性、mtime 与大小），供运行期热重载判断是否需要重新解析 JSON
     */
    public static String fingerprint(Path workspace) {
        return fingerprint(userConfigDir(), workspace);
    }

    public static String fingerprint(Path userDir, Path workspace) {
        return fileStamp(userDir == null ? null : userDir.resolve("settings.json")) + "|"
                + fileStamp(workspaceAllowFile(userDir)) + "|"
                + fileStamp(workspaceFile(workspace));
    }

    /**
     * 按文件指纹缓存的规则读取器；配置文件或受信任放行规则变化后下一次访问立刻刷新
     */
    public static Supplier<PermissionRules> cachedRules(Path workspace) {
        return new Supplier<>() {
            private volatile String stamp = ""; // 最近一次加载对应的文件指纹
            private volatile PermissionRules rules = PermissionRules.none(); // 缓存的规则快照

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

    /**
     * 计算跨平台一致的工作区隔离键（优先解析真实路径，Windows 统一归一为小写）
     */
    public static String workspaceKey(Path workspace) {
        return TrustedWorkspaceAllowStore.workspaceKey(workspace);
    }

    static Map<String, Object> readJsonObject(Path file) throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) return root;
        Map<?, ?> existing = MAPPER.readValue(Files.readAllBytes(file), Map.class);
        if (existing != null) {
            existing.forEach((key, value) -> root.put(String.valueOf(key), value));
        }
        return root;
    }

    static List<String> cleanRuleStrings(List<String> rules) {
        if (rules == null) {
            return List.of();
        }
        return rules.stream()
                .filter(rule -> rule != null && !rule.isBlank())
                .map(String::strip)
                .distinct()
                .toList();
    }

    static void collect(Object value, List<Rule> target) {
        if (!(value instanceof List<?> items)) {
            return;
        }
        for (Object item : items) {
            Rule rule = PermissionRules.parse(item == null ? "" : String.valueOf(item));
            if (rule != null) {
                target.add(rule);
            }
        }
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

    private static void putRules(Map<String, Object> permissions, String key, List<String> rules) {
        List<String> cleaned = cleanRuleStrings(rules);
        if (!cleaned.isEmpty()) {
            permissions.put(key, cleaned);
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
        return PermissionRules.of(allow, deny, ask, loadIssues);
    }

    private static Path userFile() {
        return userConfigDir().resolve("settings.json");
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
            Instant instant = attrs.lastModifiedTime().toInstant();
            return instant.getEpochSecond() + "." + instant.getNano() + ":" + attrs.size();
        } catch (IOException ignored) {
            // 文件不存在或不可读时返回统一占位指纹
            return "-";
        }
    }

    private static void merge(Path file, List<Rule> allow, List<Rule> deny, List<Rule> ask, List<String> loadIssues,
            boolean untrustedWorkspace) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        Map<?, ?> root;
        try {
            root = MAPPER.readValue(Files.readAllBytes(file), Map.class);
        } catch (IOException | RuntimeException error) {
            String issue = "读取权限配置失败 " + file + "：" + error.getMessage();
            loadIssues.add(issue);
            log.warn("{}", issue);
            return;
        }
        if (root == null) {
            String issue = "权限配置缺少 permissions 对象：" + file;
            loadIssues.add(issue);
            log.warn("{}", issue);
            return;
        }
        if (!root.containsKey("permissions")) {
            return;
        }
        if (!(root.get("permissions") instanceof Map<?, ?> permissions)) {
            String issue = "权限配置缺少 permissions 对象：" + file;
            loadIssues.add(issue);
            log.warn("{}", issue);
            return;
        }
        if (untrustedWorkspace && permissions.get("allow") instanceof List<?> configured && !configured.isEmpty()) {
            String issue = "工作区 .pilot/settings.json 中的 allow 规则不生效；请通过设置界面保存或移至用户级 ~/.pilot/settings.json";
            loadIssues.add(issue);
            log.warn("{}", issue);
        } else {
            collect(permissions.get("allow"), allow);
        }
        collect(permissions.get("deny"), deny);
        collect(permissions.get("ask"), ask);
    }
}
