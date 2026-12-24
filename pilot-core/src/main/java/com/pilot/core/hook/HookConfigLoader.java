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
        for (Path extra : extraHookFiles == null ? List.<Path>of() : extraHookFiles) {
            if (extra != null) bundleHooks.add(extra.toAbsolutePath().normalize());
        }
        for (Path hookFile : bundleHooks) {
            merge(merged, hookFile, workspace, false, skipped);
        }
        return new LoadedHooks(merged, skipped);
    }

    /**
     * 解析单个钩子配置文件，并按事件名合并进 target；落盘在工作区内的配置文件会自动标成需要信任审批
     */
    private static void merge(Map<Hooks.Event, List<Hooks.Command>> target, Path file, Path workspace,
            boolean workspaceConfig, List<Hooks.Skipped> skipped) {
        if (!Files.isRegularFile(file)) {
            return;
        }

        // 先读 JSON 文件，解析出错只记到 skipped 不抛异常，免得坏配置把主会话弄崩
        Map<?, ?> root;
        try {
            root = Jsons.readMapFile(file);
        } catch (IOException | RuntimeException e) {
            skipped.add(new Hooks.Skipped("配置文件", "读取配置失败 " + file + "：" + e.getMessage()));
            return;
        }

        // 兼容 settings.json（钩子挂在 hooks 节点下）和独立 hooks.json（顶层就是事件映射）两种结构
        Object hooks = root == null ? null : root.get("hooks");
        Map<?, ?> groups = hooks instanceof Map<?, ?> nested ? nested : root;
        if (groups == null || groups.isEmpty()) {
            return;
        }

        // 用真实物理路径判断文件是否落在工作区里，防止用软链把仓库钩子伪装成用户级配置绕过信任校验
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

        // 逐个事件解析钩子组并挂进对应事件列表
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

    /**
     * 解析工作区的真实物理路径；目录还不存在时退回规范化绝对路径
     */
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

    /**
     * 解析单个事件下的钩子组列表，检查契约依赖并展开组内每条命令规格
     */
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

    /**
     * 展开标准格式里的嵌套 hooks 数组，单条没写超时/阻断/只读属性时继承外层组的默认值
     */
    private static void parseNestedSpecs(List<?> nested, String matcher, long defaultTimeout, boolean defaultBlock,
            boolean defaultReadOnly, List<Hooks.Spec> specs) {
        for (Object hook : nested) {
            if (!(hook instanceof Map<?, ?> entry)) {
                continue;
            }
            // 没写实际命令的空项直接忽略
            String command = Jsons.asText(entry.get("command"));
            if (command.isBlank()) {
                continue;
            }

            // 子项显式声明了属性就用子项的，没声明就沿用外层组的默认设置
            long itemTimeout = entry.containsKey("timeoutSeconds")
                    ? Jsons.asLong(entry.get("timeoutSeconds"), defaultTimeout) : defaultTimeout;
            boolean itemBlock = entry.containsKey("blockOnFailure")
                    ? Boolean.parseBoolean(Jsons.asText(entry.get("blockOnFailure"))) : defaultBlock;
            boolean itemReadOnly = entry.containsKey("readOnly")
                    ? Boolean.parseBoolean(Jsons.asText(entry.get("readOnly"))) : defaultReadOnly;
            specs.add(new Hooks.Spec(matcher, command, itemTimeout, itemBlock, itemReadOnly));
        }
    }

    /**
     * 兼容数组或逗号/空格分隔字符串两种 requires 写法，抽出干净的契约名列表
     */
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
