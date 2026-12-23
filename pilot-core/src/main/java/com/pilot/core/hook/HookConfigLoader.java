package com.pilot.core.hook;

import com.pilot.core.contract.Contracts;
import com.pilot.core.plugin.PluginBundleRegistry;
import com.pilot.kit.wire.Jsons;
import lombok.Getter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 钩子配置加载器：合并用户级、工作区级、插件包与附加配置文件，解析规范并校验契约依赖
 */
final class HookConfigLoader {

    @Getter
    static class LoadedHooks {
        private final Map<Hooks.Event, List<Hooks.Command>> specs; // 按事件聚合的钩子命令列表
        private final List<Hooks.Skipped> skipped; // 因解析失败或契约缺失被跳过的钩子组

        LoadedHooks(Map<Hooks.Event, List<Hooks.Command>> specs, List<Hooks.Skipped> skipped) {
            this.specs = specs;
            this.skipped = skipped;
        }
    }

    private HookConfigLoader() {
    }

    /**
     * 读取用户级、工作区级、活跃插件包与附加钩子配置并合并；格式或读取异常记录到 skipped 而不阻断运行
     */
    static LoadedHooks load(Path workspace, Path userHome, List<Path> extraHookFiles) {
        Map<Hooks.Event, List<Hooks.Command>> merged = new LinkedHashMap<>();
        List<Hooks.Skipped> skipped = new ArrayList<>();

        // 加载用户级全局与本地配置
        if (userHome != null) {
            merge(merged, userHome.resolve(".pilot").resolve("settings.json"), workspace, false, skipped);
            merge(merged, userHome.resolve(".pilot").resolve("settings.local.json"), workspace, false, skipped);
        }

        // 加载工作区级配置（执行时需走信任校验）
        if (workspace != null) {
            merge(merged, workspace.resolve(".pilot").resolve("settings.json"), workspace, true, skipped);
            merge(merged, workspace.resolve(".pilot").resolve("settings.local.json"), workspace, true, skipped);
            merge(merged, workspace.resolve(".pilot").resolve("hooks.json"), workspace, true, skipped);
        }

        // 加载活跃插件包与调用方附加的钩子文件
        Set<Path> bundleHooks = new LinkedHashSet<>();
        Path userPlugins = userHome == null ? null : userHome.resolve(".pilot").resolve("plugins");
        bundleHooks.addAll(PluginBundleRegistry.forWorkspace(userPlugins, workspace).activeHookFiles());
        if (extraHookFiles != null) {
            for (Path extra : extraHookFiles) {
                if (extra != null) {
                    bundleHooks.add(extra.toAbsolutePath().normalize());
                }
            }
        }
        for (Path hookFile : bundleHooks) {
            merge(merged, hookFile, workspace, false, skipped);
        }
        return new LoadedHooks(merged, skipped);
    }

    private static void merge(Map<Hooks.Event, List<Hooks.Command>> target, Path file, Path workspace,
            boolean workspaceConfig, List<Hooks.Skipped> skipped) {
        if (!Files.isRegularFile(file)) {
            return;
        }
        Map<?, ?> root;
        try {
            root = Jsons.readMapFile(file);
        } catch (IOException | RuntimeException e) {
            skipped.add(new Hooks.Skipped("配置文件", "读取配置失败 " + file + "：" + e.getMessage()));
            return;
        }
        Object hooks = root == null ? null : root.get("hooks");
        Map<?, ?> groups = hooks instanceof Map<?, ?> nested ? nested : root;
        if (groups == null || groups.isEmpty()) {
            return;
        }

        Path source;
        try {
            source = file.toRealPath();
        } catch (IOException invalidSource) {
            return;
        }
        Path canonicalWorkspace = resolveCanonicalWorkspace(workspace);
        boolean needsTrust = workspaceConfig || canonicalWorkspace != null && source.startsWith(canonicalWorkspace);
        Path directory = canonicalWorkspace == null
                ? Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize()
                : canonicalWorkspace;

        for (Map.Entry<?, ?> entry : groups.entrySet()) {
            Hooks.Event event = Hooks.Event.parse(String.valueOf(entry.getKey()));
            if (event == null) {
                continue;
            }
            List<Hooks.Spec> parsed = parseSpecs(entry.getValue(), skipped);
            if (parsed.isEmpty()) {
                continue;
            }
            for (Hooks.Spec spec : parsed) {
                target.computeIfAbsent(event, key -> new ArrayList<>())
                        .add(new Hooks.Command(event, spec, directory, source, needsTrust));
            }
        }
    }

    private static Path resolveCanonicalWorkspace(Path workspace) {
        if (workspace == null) {
            return null;
        }
        try {
            return workspace.toRealPath();
        } catch (IOException ignored) {
            return workspace.toAbsolutePath().normalize();
        }
    }

    private static List<Hooks.Spec> parseSpecs(Object value, List<Hooks.Skipped> skipped) {
        List<Hooks.Spec> specs = new ArrayList<>();
        if (!(value instanceof List<?> items)) {
            return specs;
        }
        for (Object item : items) {
            if (!(item instanceof Map<?, ?> group)) {
                continue;
            }
            String matcher = Jsons.asText(group.get("matcher"));
            long timeout = Jsons.asLong(group.get("timeoutSeconds"), 0);
            boolean block = Boolean.parseBoolean(Jsons.asText(group.get("blockOnFailure")));
            boolean readOnly = Boolean.parseBoolean(Jsons.asText(group.get("readOnly")));

            // 契约依赖不满足时整组不加载，并将原因记入 skipped 便于诊断
            List<String> requires = contractRefs(group.get("requires"));
            Contracts.Check check = Contracts.check(requires);
            if (!check.satisfied()) {
                skipped.add(new Hooks.Skipped(matcher, check.describe()));
                continue;
            }

            // 兼容标准格式（hooks 数组内 command）与简化格式（顶层直接写 command）
            if (group.get("hooks") instanceof List<?> nested) {
                parseNestedSpecs(nested, matcher, timeout, block, readOnly, specs);
            }
            String direct = Jsons.asText(group.get("command"));
            if (!direct.isBlank()) {
                specs.add(new Hooks.Spec(matcher, direct, timeout, block, readOnly));
            }
        }
        return specs;
    }

    private static void parseNestedSpecs(List<?> nested, String matcher, long defaultTimeout, boolean defaultBlock,
            boolean defaultReadOnly, List<Hooks.Spec> specs) {
        for (Object hook : nested) {
            if (!(hook instanceof Map<?, ?> entry)) {
                continue;
            }
            String command = Jsons.asText(entry.get("command"));
            if (command.isBlank()) {
                continue;
            }
            long itemTimeout = entry.containsKey("timeoutSeconds")
                    ? Jsons.asLong(entry.get("timeoutSeconds"), defaultTimeout) : defaultTimeout;
            boolean itemBlock = entry.containsKey("blockOnFailure")
                    ? Boolean.parseBoolean(Jsons.asText(entry.get("blockOnFailure"))) : defaultBlock;
            boolean itemReadOnly = entry.containsKey("readOnly")
                    ? Boolean.parseBoolean(Jsons.asText(entry.get("readOnly"))) : defaultReadOnly;
            specs.add(new Hooks.Spec(matcher, command, itemTimeout, itemBlock, itemReadOnly));
        }
    }

    private static List<String> contractRefs(Object value) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof List<?> list) {
            return list.stream().filter(entry -> entry instanceof String).map(entry -> ((String) entry).strip())
                    .filter(entry -> !entry.isBlank()).toList();
        }
        String raw = Jsons.asText(value);
        return raw.isBlank() ? List.of()
                : Arrays.stream(raw.split("[,，\\s]+")).filter(entry -> !entry.isBlank()).toList();
    }
}
