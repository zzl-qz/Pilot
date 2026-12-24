package com.pilot.server.pipeline;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.representer.Representer;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Frontmatter;
import com.pilot.kit.util.Checks;
import com.pilot.server.store.PilotDataDir;

import lombok.extern.slf4j.Slf4j;

/**
 * 流水线来自内置模板、用户目录和项目的 {@code .pilot/pipelines/}。
 * 用户可以自己改用同名模板，项目里的配置不能悄悄替换内置流水线。
 */
@Service
@Slf4j
public class PipelineStore {

    static final long MAX_PIPELINE_BYTES = 256L * 1024; // 单个流水线 YAML 文件大小上限（256 KB）
    private static final Set<String> BUILTIN_NAMES =
        builtins().stream().map(PipelineDefinition::name).collect(Collectors.toUnmodifiableSet()); // 受保护的内置流水线名称集合

    private final Path userRoot; // 用户级流水线持久化根目录

    public PipelineStore(PilotDataDir dataDir) {
        PilotDataDir checked = Checks.isNotNull(dataDir, "dataDir 不能为空");
        this.userRoot = checked.file("pipelines").toAbsolutePath().normalize();
    }

    /** 先放内置模板，再读用户和项目配置，哪些名字可以覆盖由读取单个文件时判断。 */
    public List<PipelineDefinition> list(Path workspace) {
        Map<String, PipelineDefinition> merged = new LinkedHashMap<>();
        for (PipelineDefinition builtin : builtins()) {
            merged.put(builtin.name(), builtin);
        }
        loadDir(userRoot, "user", merged);
        if (workspace != null) {
            loadDir(projectRoot(workspace), "project", merged);
        }
        return merged.values().stream().sorted(Comparator.comparing(PipelineDefinition::name)).toList();
    }

    /** 查找和列表共用同一份合并结果，界面看到的就是执行时用的定义。 */
    public Optional<PipelineDefinition> find(Path workspace, String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String key = name.strip().toLowerCase(Locale.ROOT);
        return list(workspace).stream().filter(item -> item.name().equals(key)).findFirst();
    }

    /** 将自定义流水线保存为 YAML，支持跨任务与团队复用；项目级不允许覆盖内置模板名称。 */
    public PipelineDefinition save(Path workspace, String rawScope, PipelineDefinition definition) {
        Checks.isNotNull(definition, "流水线定义不能为空");
        String scope = "user".equalsIgnoreCase(rawScope) ? "user" : "project";
        // 项目文件可能随仓库一起下载，不能让同名文件把用户熟悉的内置命令换掉。
        if ("project".equals(scope) && isBuiltinName(definition.name())) {
            throw new IllegalArgumentException("项目级流水线不允许覆盖内置流水线名称 `" + definition.name() + "`，请使用非内置自定义名称");
        }
        Path root = "user".equals(scope) ? userRoot : projectRoot(workspace);
        Checks.isNotNull(root, "保存项目级流水线需要有效的工作区路径");
        PipelineDefinition normalized = new PipelineDefinition(definition.name(), definition.description(), scope,
            definition.steps(), definition.requireApproval());
        try {
            // 整份内容写好再替换，避免别的会话读到半份配置。
            Path target = root.resolve(normalized.name() + ".yaml").normalize();
            Checks.isTrue(target.startsWith(root), "非法流水线文件名");
            FileTrees.writeAtomic(target, toYaml(normalized));
            return normalized;
        } catch (IOException e) {
            throw new UncheckedIOException("保存流水线失败：" + e.getMessage(), e);
        }
    }

    /** 只处理选定的目录，删掉覆盖用的文件后，下一次列表里可能再次出现同名模板。 */
    public boolean delete(Path workspace, String rawScope, String rawName) {
        String name = Checks.isNotBlank(rawName, "流水线名称不能为空").toLowerCase(Locale.ROOT);
        Checks.isTrue(name.matches("[a-z0-9][a-z0-9_-]{0,63}"), "非法流水线名称");
        Path root = "user".equalsIgnoreCase(rawScope) ? userRoot : projectRoot(workspace);
        if (root == null) {
            return false;
        }
        try {
            // 读取时支持两种扩展名，删除也得都查，否则另一份会重新生效。
            boolean removedYaml = Files.deleteIfExists(root.resolve(name + ".yaml"));
            boolean removedYml = Files.deleteIfExists(root.resolve(name + ".yml"));
            return removedYaml || removedYml;
        } catch (IOException e) {
            throw new UncheckedIOException("删除流水线失败：" + e.getMessage(), e);
        }
    }

    /** 没有任何本地配置也能单独审查、先测后修，或者从审查一路做到生成走查文档。 */
    public static List<PipelineDefinition> builtins() {
        return List.of(
            new PipelineDefinition("per-file-review", "按当前改动文件并发派生多个只读 reviewer 子代理（每个变更文件一位审查者），按 P0/P1/P2 汇总缺陷。",
                "builtin",
                List.of(new PipelineDefinition.Step("review", PipelineDefinition.KIND_PER_FILE_REVIEW, "逐文件并行审查", "",
                    "reviewer", "检查该文件改动的正确性、边界条件、跨平台兼容性、安全性与未覆盖测试，仅输出 P0/P1/P2 问题或 PASS。", 1, true, false, ""))),
            new PipelineDefinition("test-then-fix", "自动运行构建与测试；若失败则解析编译器/测试错误流、派发修复并重试，直到通过或触及重试上限。", "builtin",
                List.of(new PipelineDefinition.Step("verify-fix", PipelineDefinition.KIND_TEST_THEN_FIX, "先测后修闭环", "",
                    "worker", "根据结构化错误定位修复根因，严禁跳过或弱化断言。", 3, false, false, ""))),
            // 完整流程先审查再验证，前一步没过就不会生成走查文档。
            new PipelineDefinition("full-delivery", "完整交付流水线：逐文件并行审查 → 先测后修验证闭环 → 生成走查文档（Walkthrough）。", "builtin",
                List.of(
                    new PipelineDefinition.Step("review", PipelineDefinition.KIND_PER_FILE_REVIEW, "逐文件并行审查", "",
                        "reviewer", "审阅该文件改动是否存在高/中危缺陷或遗漏边界。", 1, true, false, ""),
                    new PipelineDefinition.Step("verify-fix", PipelineDefinition.KIND_TEST_THEN_FIX, "构建测试与自修正", "",
                        "worker", "修复所有测试与编译失败并保证回归全绿。", 3, false, false, ""),
                    new PipelineDefinition.Step("walkthrough", PipelineDefinition.KIND_WALKTHROUGH, "生成走查文档", "", "",
                        "", 1, false, false, ""))));
    }

    public static boolean isBuiltinName(String name) {
        return name != null && BUILTIN_NAMES.contains(name.strip().toLowerCase(Locale.ROOT));
    }

    private static Path projectRoot(Path workspace) {
        return workspace == null ? null : workspace.toAbsolutePath().normalize().resolve(".pilot").resolve("pipelines");
    }

    /** 目录里的文件按名字排序，多个文件写了同一个流水线名时，后读到的生效。 */
    private static void loadDir(Path dir, String source, Map<String, PipelineDefinition> target) {
        if (dir == null || !Files.isDirectory(dir)) return;
        try (Stream<Path> stream = Files.list(dir)) {
            for (Path file : stream.filter(Files::isRegularFile).sorted().toList()) {
                loadPipelineFile(file, source, target);
            }
        } catch (IOException e) {
            log.debug("读取流水线目录 {} 失败: {}", dir, e.getMessage());
        }
    }

    /** 单个文件损坏或超限时只跳过这一份，其余模板仍然可用。 */
    private static void loadPipelineFile(Path file, String source, Map<String, PipelineDefinition> target) {
        String filename = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!filename.endsWith(".yaml") && !filename.endsWith(".yml")) return;
        try {
            // 先查磁盘大小再读入内存，并限制别名展开与嵌套深度，防止恶意 YAML 拖垮解析器。
            long size = Files.size(file);
            if (size > MAX_PIPELINE_BYTES) {
                log.warn("跳过超大流水线配置文件 {}（{} 字节，上限 {} 字节）", file, size, MAX_PIPELINE_BYTES);
                return;
            }
            Yaml yaml = new Yaml(new SafeConstructor(Frontmatter.loaderOptions((int)MAX_PIPELINE_BYTES)));
            PipelineDefinition parsed =
                parseYaml(yaml, Files.readString(file, StandardCharsets.UTF_8), stripExt(filename), source);
            if (parsed == null) return;
            // 直接放进仓库的配置没走过保存接口，这里也得拦住冒用内置名的文件。
            if ("project".equals(source) && isBuiltinName(parsed.name())) {
                log.warn("忽略工作区流水线 {}：不允许不受信任的工作区配置静默覆盖内置流水线 `{}`", file, parsed.name());
                return;
            }
            target.put(parsed.name(), parsed);
        } catch (RuntimeException | IOException e) {
            log.warn("跳过损坏的流水线配置文件 {}: {}", file, e.getMessage());
        }
    }

    /** 按文件里的先后顺序还原步骤，没写全的可选项在这里补齐。 */
    private static PipelineDefinition parseYaml(Yaml yaml, String text, String fallbackName, String source) {
        Object loaded = yaml.load(text);
        if (!(loaded instanceof Map<?, ?> rawMap)) {
            return null;
        }
        String name = stringField(rawMap, "name", fallbackName);
        String desc = stringField(rawMap, "description", "");
        // 手写配置可能用下划线，也可能照着接口用驼峰写法，两种都能读。
        boolean requireApproval = boolField(rawMap, "requireApproval", boolField(rawMap, "require_approval", false));
        Object rawSteps = rawMap.get("steps");
        if (!(rawSteps instanceof List<?> list) || list.isEmpty()) {
            return null;
        }
        List<PipelineDefinition.Step> steps = new ArrayList<>();
        int idx = 1;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> stepMap)) {
                continue;
            }
            // 没写编号时按顺序补一个，后面的报告才能指出哪一步失败。
            String id = stringField(stepMap, "id", "step_" + idx++);
            String kind = stringField(stepMap, "kind", "");
            String title = stringField(stepMap, "title", id);
            String command = stringField(stepMap, "command", "");
            String role = stringField(stepMap, "role", "");
            String prompt = stringField(stepMap, "prompt", "");
            int maxRetries = intField(stepMap, "maxRetries", intField(stepMap, "max_retries", 3));
            boolean parallel = boolField(stepMap, "parallel", PipelineDefinition.KIND_PER_FILE_REVIEW.equals(kind));
            boolean stepApproval = boolField(stepMap, "requireApproval", boolField(stepMap, "require_approval", false));
            String approvalPrompt = stringField(stepMap, "approvalPrompt", stringField(stepMap, "approval_prompt", ""));
            steps.add(new PipelineDefinition.Step(id, kind, title, command, role, prompt, maxRetries, parallel,
                stepApproval, approvalPrompt));
        }
        return steps.isEmpty() ? null : new PipelineDefinition(name, desc, source, steps, requireApproval);
    }

    /** 把步骤按实际执行顺序写回文件，方便手改和比较版本差异。 */
    private static String toYaml(PipelineDefinition definition) {
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        Yaml yaml = new Yaml(new Representer(options), options);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("name", definition.name());
        root.put("description", definition.description());
        // 整条流水线要不要审批与单步是否暂停确认是两个设置，分开写。
        if (definition.requireApproval()) {
            root.put("requireApproval", true);
        }
        List<Map<String, Object>> stepMaps = new ArrayList<>();
        for (PipelineDefinition.Step step : definition.steps()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", step.id());
            item.put("kind", step.kind());
            if (!step.title().isEmpty()) {
                item.put("title", step.title());
            }
            if (!step.command().isEmpty()) {
                item.put("command", step.command());
            }
            if (!step.role().isEmpty()) {
                item.put("role", step.role());
            }
            if (!step.prompt().isEmpty()) {
                item.put("prompt", step.prompt());
            }
            // 读文件时默认重试三次，只有改过次数才需要记下来。
            if (step.maxRetries() != 3) {
                item.put("maxRetries", step.maxRetries());
            }
            if (step.parallel()) {
                item.put("parallel", true);
            }
            if (step.requireApproval()) {
                item.put("requireApproval", true);
            }
            if (!step.approvalPrompt().isEmpty()) {
                item.put("approvalPrompt", step.approvalPrompt());
            }
            stepMaps.add(item);
        }
        root.put("steps", stepMaps);
        return yaml.dump(root);
    }

    private static String stripExt(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot > 0 ? filename.substring(0, dot) : filename;
    }

    private static String stringField(Map<?, ?> map, String key, String fallback) {
        Object value = map.get(key);
        return value == null || value.toString().isBlank() ? fallback : value.toString().strip();
    }

    private static int intField(Map<?, ?> map, String key, int fallback) {
        return parseInt(map.get(key), fallback);
    }

    /** 手写的重试次数可能带引号，读不成数字时沿用默认值。 */
    static int parseInt(Object value, int fallback) {
        if (value instanceof Number n) return n.intValue();
        if (!(value instanceof String s) || s.isBlank()) return fallback;
        try {
            return Integer.parseInt(s.strip());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static boolean boolField(Map<?, ?> map, String key, boolean fallback) {
        Object value = map.get(key);
        if (value instanceof Boolean b) {
            return b;
        }
        return value == null ? fallback : Boolean.parseBoolean(value.toString().strip());
    }
}
