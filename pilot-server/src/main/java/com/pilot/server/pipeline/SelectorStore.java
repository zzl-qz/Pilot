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
 * 选择器按名字复用，同名时项目目录 {@code .pilot/selectors/} 优先，其次是用户目录和内置规则。
 */
@Service
@Slf4j
public class SelectorStore {

    static final long MAX_SELECTOR_BYTES = 256L * 1024; // 单个选择器 YAML 文件大小上限（256 KB）

    private final Path userRoot; // 用户级选择器持久化根目录

    public SelectorStore(PilotDataDir dataDir) {
        PilotDataDir checked = Checks.isNotNull(dataDir, "dataDir 不能为空");
        this.userRoot = checked.file("selectors").toAbsolutePath().normalize();
    }

    /** 同名规则后读到的生效，项目能覆盖用户配置，用户也能覆盖内置规则。 */
    public List<SelectorDefinition> list(Path workspace) {
        Map<String, SelectorDefinition> byName = new LinkedHashMap<>();
        for (SelectorDefinition builtin : builtins()) {
            byName.put(builtin.name(), builtin);
        }
        loadDir(userRoot, "user", byName);
        if (workspace != null) {
            loadDir(workspace.resolve(".pilot").resolve("selectors"), "project", byName);
        }
        return byName.values().stream().sorted(Comparator.comparing(SelectorDefinition::name)).toList();
    }

    /** 名字不区分大小写，查询使用列表里当前生效的版本。 */
    public Optional<SelectorDefinition> find(Path workspace, String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String key = name.strip().toLowerCase(Locale.ROOT);
        return list(workspace).stream().filter(item -> item.name().equalsIgnoreCase(key)).findFirst();
    }

    /** 将规则写入用户目录或当前项目，返回实际落盘的名称和来源。 */
    public SelectorDefinition save(Path workspace, String scope, SelectorDefinition definition) {
        Checks.isNotNull(definition, "选择器定义不能为空");
        // 名称也用作文件名，先限制能用的字符再拼路径。
        String slug = sanitizeName(definition.name());
        boolean projectScope = !"user".equalsIgnoreCase(scope);
        Path dir = resolveTargetDir(workspace, projectScope);
        SelectorDefinition normalized = new SelectorDefinition(slug, definition.version(), definition.description(),
            definition.kind(), definition.language(), definition.includeGlobs(), definition.excludeGlobs(),
            definition.pattern(), definition.symbolKind(), definition.contextLines(), definition.maxCandidates(),
            projectScope ? "project" : "user");
        try {
            // 先确认写入位置仍在目标目录，再用整份新配置替换旧文件。
            Path target = dir.resolve(slug + ".yaml").normalize();
            Checks.isTrue(target.startsWith(dir), "非法选择器文件名：" + slug);
            FileTrees.writeAtomic(target, toYaml(normalized));
            return normalized;
        } catch (IOException e) {
            throw new UncheckedIOException("保存选择器失败：" + slug, e);
        }
    }

    /** 两种扩展名都能被加载，删除时只在指定范围里同时清理。 */
    public boolean delete(Path workspace, String scope, String name) {
        String slug = sanitizeName(name);
        Path dir = resolveTargetDir(workspace, !"user".equalsIgnoreCase(scope));
        Path yamlTarget = dir.resolve(slug + ".yaml").normalize();
        Path ymlTarget = dir.resolve(slug + ".yml").normalize();
        Checks.isTrue(yamlTarget.startsWith(dir) && ymlTarget.startsWith(dir), "非法选择器文件名：" + slug);
        try {
            boolean removedYaml = Files.deleteIfExists(yamlTarget);
            boolean removedYml = Files.deleteIfExists(ymlTarget);
            return removedYaml || removedYml;
        } catch (IOException e) {
            throw new UncheckedIOException("删除选择器失败：" + slug, e);
        }
    }

    /** 用户配置有固定目录，项目配置必须先确定是哪个工作区。 */
    private Path resolveTargetDir(Path workspace, boolean projectScope) {
        if (projectScope) {
            Checks.isTrue(workspace != null && Files.isDirectory(workspace), "保存到项目级选择器需要有效工作区目录");
            return workspace.resolve(".pilot").resolve("selectors").toAbsolutePath().normalize();
        }
        return userRoot;
    }

    private static String sanitizeName(String raw) {
        String clean = Checks.isNotBlank(raw, "选择器名称不能为空").toLowerCase(Locale.ROOT);
        Checks.isTrue(clean.matches("[a-z0-9][a-z0-9_-]{0,63}"), "选择器名称只允许小写字母、数字、连字符和下划线：" + raw);
        return clean;
    }

    /** 内置扫描规则先圈出值得检查的位置，是否真的有问题还要结合代码判断。 */
    private static List<SelectorDefinition> builtins() {
        return List.of(
            new SelectorDefinition("security-sink-audit", "1.0", "扫描命令执行、动态求值、反序列化与原始 SQL 拼接等高危安全汇点。",
                SelectorDefinition.KIND_REGEX, "",
                List.of("**/*.java", "**/*.ts", "**/*.tsx", "**/*.js", "**/*.mjs", "**/*.py", "**/*.go"),
                List.of("**/test/**", "**/*Test.*", "**/*.test.*"),
                "(Runtime\\.getRuntime\\(\\)\\.exec|ProcessBuilder|eval\\(|new Function\\(|ObjectInputStream|execSync\\(|innerHTML\\s*=|SELECT\\s+.+\\+\\s*[a-zA-Z_])",
                "", 3, 200, "builtin"),
            new SelectorDefinition("error-swallow-audit", "1.0", "定位可能吞掉异常或缺少错误处理的 catch/except 结构化代码块。",
                SelectorDefinition.KIND_REGEX, "", List.of("**/*.java", "**/*.ts", "**/*.tsx", "**/*.js", "**/*.py"),
                List.of("**/test/**", "**/*Test.*", "**/*.test.*"),
                "(catch\\s*\\([^)]*\\)\\s*\\{\\s*\\}|except\\s*:?\\s*pass)", "", 2, 200, "builtin"),
            // 迁移时要看定义本身，按符号取出整段，方便一起检查签名和实现。
            new SelectorDefinition("deprecated-api-scan", "1.0", "定位带 @Deprecated 标记或待迁移接口的方法/类型定义，用于批量迁移分片。",
                SelectorDefinition.KIND_SYMBOL, "", List.of("**/*.java", "**/*.ts", "**/*.tsx", "**/*.py"), List.of(),
                "(Deprecated|Legacy|Old|V1)", "", 2, 200, "builtin"));
    }

    /** 按文件名顺序读取，同一目录存在同名规则时结果也可预期。 */
    private static void loadDir(Path dir, String source, Map<String, SelectorDefinition> target) {
        if (dir == null || !Files.isDirectory(dir)) return;
        try (Stream<Path> stream = Files.list(dir)) {
            for (Path file : stream.filter(Files::isRegularFile).sorted().toList()) {
                loadSelectorFile(file, source, target);
            }
        } catch (IOException e) {
            log.debug("读取选择器目录 {} 失败: {}", dir, e.getMessage());
        }
    }

    /** 一份配置读坏或超限时单独记录并跳过，继续加载目录里其他规则。 */
    private static void loadSelectorFile(Path file, String source, Map<String, SelectorDefinition> target) {
        String filename = file.getFileName().toString().toLowerCase(Locale.ROOT);
        if (!filename.endsWith(".yaml") && !filename.endsWith(".yml")) return;
        try {
            // 先查磁盘大小再读入内存，并限制别名展开与嵌套深度，防止恶意 YAML 拖垮解析器。
            long size = Files.size(file);
            if (size > MAX_SELECTOR_BYTES) {
                log.warn("跳过超大选择器配置 {}（{} 字节，上限 {} 字节）", file, size, MAX_SELECTOR_BYTES);
                return;
            }
            Yaml yaml = new Yaml(new SafeConstructor(Frontmatter.loaderOptions((int)MAX_SELECTOR_BYTES)));
            SelectorDefinition parsed =
                parseYaml(yaml, Files.readString(file, StandardCharsets.UTF_8), stripExt(filename), source);
            if (parsed == null) return;
            target.put(parsed.name(), parsed);
        } catch (RuntimeException | IOException e) {
            log.warn("跳过损坏的选择器配置 {}: {}", file, e.getMessage());
        }
    }

    /** 读取手写的选择器配置，没写名字时沿用文件名。 */
    private static SelectorDefinition parseYaml(Yaml yaml, String text, String fallbackName, String source) {
        Object loaded = yaml.load(text);
        if (!(loaded instanceof Map<?, ?> map)) {
            return null;
        }
        String name = str(map, "name", fallbackName);
        String version = str(map, "version", "1.0");
        String description = str(map, "description", "");
        String kind = str(map, "kind", SelectorDefinition.KIND_REGEX);
        String language = str(map, "language", "");
        // 路径范围和行数等字段都允许用驼峰或下划线写法。
        List<String> includes = strList(map.get("includeGlobs"), map.get("include_globs"));
        List<String> excludes = strList(map.get("excludeGlobs"), map.get("exclude_globs"));
        String pattern = str(map, "pattern", "");
        // 没有匹配条件就跳过，避免空正则把每个位置都选进来。
        if (pattern.isEmpty()) {
            return null;
        }
        String symbolKind = str(map, "symbolKind", str(map, "symbol_kind", ""));
        int contextLines = PipelineStore.parseInt(map.get("contextLines"),
            PipelineStore.parseInt(map.get("context_lines"), SelectorDefinition.DEFAULT_CONTEXT_LINES));
        int maxCandidates = PipelineStore.parseInt(map.get("maxCandidates"),
            PipelineStore.parseInt(map.get("max_candidates"), SelectorDefinition.DEFAULT_MAX_CANDIDATES));
        return new SelectorDefinition(name, version, description, kind, language, includes, excludes, pattern,
            symbolKind, contextLines, maxCandidates, source);
    }

    /** 保存用户能编辑的筛选条件，规则属于哪个范围由文件所在目录决定。 */
    private static String toYaml(SelectorDefinition def) {
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setPrettyFlow(true);
        Yaml yaml = new Yaml(new Representer(options), options);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("name", def.name());
        root.put("version", def.version());
        root.put("description", def.description());
        root.put("kind", def.kind());
        // 没有限制的语言和路径不写空值，方便直接读出这份规则在筛什么。
        if (!def.language().isEmpty()) {
            root.put("language", def.language());
        }
        if (!def.includeGlobs().isEmpty()) {
            root.put("includeGlobs", def.includeGlobs());
        }
        if (!def.excludeGlobs().isEmpty()) {
            root.put("excludeGlobs", def.excludeGlobs());
        }
        root.put("pattern", def.pattern());
        if (!def.symbolKind().isEmpty()) {
            root.put("symbolKind", def.symbolKind());
        }
        // 上下文长度和条数限制始终写明，方便下次复用相同范围。
        root.put("contextLines", def.contextLines());
        root.put("maxCandidates", def.maxCandidates());
        return yaml.dump(root);
    }

    private static String stripExt(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot > 0 ? filename.substring(0, dot) : filename;
    }

    private static String str(Map<?, ?> map, String key, String fallback) {
        Object value = map.get(key);
        return value == null || value.toString().isBlank() ? fallback : value.toString().strip();
    }

    /** 优先读驼峰字段，缺失才看下划线版本，列表中的空白项不参与路径筛选。 */
    private static List<String> strList(Object primary, Object secondary) {
        Object chosen = primary != null ? primary : secondary;
        if (!(chosen instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item != null && !item.toString().isBlank()) {
                out.add(item.toString().strip());
            }
        }
        return List.copyOf(out);
    }
}
