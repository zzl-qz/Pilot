package com.pilot.core.permission;

import com.pilot.core.permission.PermissionRules.Rule;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 用户侧受信任工作区放行存储（{@code ~/.pilot/workspace-allow.json}）
 * <p>
 * 规则按规范化工作区键隔离，既保证用户审批「记住」后立即生效，
 * 又防止外部克隆仓库通过 {@code .pilot/settings.json} 注入不可信放行规则。
 */
@Slf4j
final class TrustedWorkspaceAllowStore {

    private static final Object LOCK = new Object(); // 串行化受信任工作区放行文件的并发读写

    private TrustedWorkspaceAllowStore() {
    }

    /**
     * 整体覆盖某工作区的受信任 allow 规则列表；列表为空时删掉该工作区条目
     */
    static void save(Path userDir, Path workspace, List<String> allow) throws IOException {
        Checks.isNotNull(workspace, () -> new IOException("没有工作区，无法保存放行规则"));
        Path file = Checks.isNotNull(PermissionRuleStore.workspaceAllowFile(userDir),
                () -> new IOException("缺少用户配置目录，无法保存放行规则"));

        // 锁内读改写整份 workspace-allow.json，防止并发审批把彼此刚存的规则覆盖掉
        String key = workspaceKey(workspace);
        List<String> cleaned = PermissionRuleStore.cleanRuleStrings(allow);
        synchronized (LOCK) {
            Map<String, Object> root = PermissionRuleStore.readJsonObject(file);
            Map<String, List<String>> workspaces = readWorkspaceAllowMap(root);
            if (cleaned.isEmpty()) {
                workspaces.remove(key);
            } else {
                workspaces.put(key, cleaned);
            }
            writeFile(file, root, workspaces);
        }
    }

    /**
     * 给指定工作区原子追加一条受信任 allow 规则（自动去重），并返回追加后的完整列表
     */
    static List<String> append(Path userDir, Path workspace, String rule) throws IOException {
        Checks.isNotNull(workspace, () -> new IOException("没有工作区，无法保存放行规则"));
        Path file = Checks.isNotNull(PermissionRuleStore.workspaceAllowFile(userDir),
                () -> new IOException("缺少用户配置目录，无法保存放行规则"));

        // 锁内完成「读取旧列表 -> 去重追加 -> 原子写盘」，避免连点两次“始终允许”丢规则
        String cleanedRule = Copies.trimmed(rule);
        String key = workspaceKey(workspace);
        synchronized (LOCK) {
            Map<String, Object> root = PermissionRuleStore.readJsonObject(file);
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
            writeFile(file, root, workspaces);
            return List.copyOf(current);
        }
    }

    /**
     * 读取 ~/.pilot/workspace-allow.json 并把当前工作区对应的 allow 规则并入目标列表
     */
    static void merge(Path file, Path workspace, List<Rule> allow, List<String> loadIssues) {
        if (file == null || workspace == null || !Files.isRegularFile(file)) {
            return;
        }

        // 文件坏掉时记告警并降级为空，不影响主流程启动
        Map<?, ?> root;
        try {
            root = PermissionRuleStore.MAPPER.readValue(Files.readAllBytes(file), Map.class);
        } catch (IOException | RuntimeException error) {
            String issue = "读取用户工作区放行配置失败 " + file + "：" + error.getMessage();
            loadIssues.add(issue);
            log.warn("{}", issue);
            return;
        }

        // 只取当前工作区键名下的规则，确保不同项目的授权互相隔离
        if (root == null || !(root.get("workspaces") instanceof Map<?, ?> workspaces)) {
            return;
        }
        PermissionRuleStore.collect(resolveConfiguredRules(workspaces, workspace), allow);
    }

    /**
     * 先按真实路径键查，查不到再按原始规范化路径兜底，兼容软链或目录未创建时的历史键
     */
    private static Object resolveConfiguredRules(Map<?, ?> workspaces, Path workspace) {
        Object configured = workspaces.get(workspaceKey(workspace));
        if (configured != null) return configured;
        // 兼容符号链接或相对路径归一化差异
        String fallback = workspace.toAbsolutePath().normalize().toString().replace('\\', '/');
        if (HostOs.isWindows()) fallback = fallback.toLowerCase(Locale.ROOT);
        return workspaces.get(fallback);
    }

    /**
     * 计算跨平台一致的工作区唯一键：尽量解真实路径、统一正斜杠、去末尾斜杠，Windows 转小写
     */
    static String workspaceKey(Path workspace) {
        Path normalized = Checks.isNotNull(workspace, "工作区路径 workspace 不能为空").toAbsolutePath().normalize();
        try {
            if (Files.exists(normalized)) {
                normalized = normalized.toRealPath();
            }
        } catch (IOException ignored) {
            // 真实路径不可解析时回落为规范化绝对路径
        }
        String key = normalized.toString().replace('\\', '/');
        while (key.length() > 1 && key.endsWith("/")) {
            key = key.substring(0, key.length() - 1);
        }
        return HostOs.isWindows() ? key.toLowerCase(Locale.ROOT) : key;
    }

    /**
     * 从根 JSON 中抽出 workspaces 映射表并清洗每条工作区的规则数组
     */
    private static Map<String, List<String>> readWorkspaceAllowMap(Map<String, Object> root) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        if (!(root.get("workspaces") instanceof Map<?, ?> entries)) return result;
        for (Map.Entry<?, ?> entry : entries.entrySet()) {
            if (entry.getKey() == null || !(entry.getValue() instanceof List<?> values)) continue;
            List<String> cleaned = cleanRawAllowList(values);
            if (!cleaned.isEmpty()) result.put(String.valueOf(entry.getKey()), cleaned);
        }
        return result;
    }

    /**
     * 清洗反序列化出来的原始列表：去空、去首尾空白并去重
     */
    private static List<String> cleanRawAllowList(List<?> values) {
        return values.stream()
                .filter(item -> item != null && !String.valueOf(item).isBlank())
                .map(item -> String.valueOf(item).strip())
                .distinct()
                .toList();
    }

    /**
     * 原子写回 workspace-allow.json，并把目录和文件权限收紧到仅当前用户可读写（0700 / 0600）
     */
    private static void writeFile(Path file, Map<String, Object> root, Map<String, List<String>> workspaces)
            throws IOException {
        if (workspaces.isEmpty()) {
            root.remove("workspaces");
        } else {
            root.put("workspaces", workspaces);
        }
        Files.createDirectories(file.getParent());
        applyPosixPermissions(file.getParent(), "rwx------");
        FileTrees.writeAtomic(file, PermissionRuleStore.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
        applyPosixPermissions(file, "rw-------");
    }

    /**
     * 在 POSIX 系统上收紧文件权限位，Windows 等不支持 POSIX 的平台静默跳过
     */
    private static void applyPosixPermissions(Path path, String perms) {
        try {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(perms));
        } catch (IOException | UnsupportedOperationException ignored) {
            // 非 POSIX 文件系统（如 Windows）跳过 POSIX 权限位设置
        }
    }
}
