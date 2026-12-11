package com.pilot.core.plugin;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.Jsons;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import lombok.extern.slf4j.Slf4j;

/**
 * 插件五件套目录包注册表：扫描多级安装根目录（工作区优先于用户级），执行安全拷贝安装、启停持久化、
 * 限域卸载以及五类组件（外加可选 {@code tools/}）的活跃路径发现。
 */
@Slf4j
public final class PluginBundleRegistry {

    public static final String STATE_FILE = "plugins-state.json";
    public static final String DISABLED_MARKER = ".disabled";
    private static final int MAX_COPY_FILES = 500;
    private static final long MAX_COPY_BYTES = 32L * 1024 * 1024;
    private static final String EXTERNAL_TOOL_MANIFEST = "manifest.json";

    /** 一个插件安装根目录及其作用域标签（列表靠前优先级更高，同名时工作区遮蔽用户级）。 */
    public record RootSpec(String scope, Path directory) {
        public RootSpec {
            scope = Copies.trimmedOr(scope, PluginBundle.SCOPE_USER);
            directory = Objects.requireNonNull(directory, "directory must not be null").toAbsolutePath().normalize();
        }
    }

    private record StoredState(Boolean enabled, Instant installedAt, String sourcePath) {
    }

    private final List<RootSpec> roots;

    public PluginBundleRegistry(List<RootSpec> roots) {
        this.roots = deduplicateRoots(roots);
    }

    public PluginBundleRegistry(Path userRoot, Path workspaceRoot) {
        List<RootSpec> list = new ArrayList<>();
        if (workspaceRoot != null) {
            list.add(new RootSpec(PluginBundle.SCOPE_WORKSPACE, workspaceRoot));
        }
        if (userRoot != null) {
            list.add(new RootSpec(PluginBundle.SCOPE_USER, userRoot));
        }
        this.roots = deduplicateRoots(list);
    }

    /** 按默认约定构建注册表：工作区 {@code <workspace>/.pilot/plugins} 优先于用户级 {@code ~/.pilot/plugins}。 */
    public static PluginBundleRegistry forWorkspace(Path workspace) {
        Path userHome = Path.of(System.getProperty("user.home", ".")).toAbsolutePath().normalize();
        return forWorkspace(userHome.resolve(".pilot").resolve("plugins"), workspace);
    }

    /** 按指定用户根目录与可选工作区构建注册表（工作区目录固定为 {@code <workspace>/.pilot/plugins}）。 */
    public static PluginBundleRegistry forWorkspace(Path userPluginsRoot, Path workspace) {
        Path workspacePlugins =
            workspace == null ? null : workspace.toAbsolutePath().normalize().resolve(".pilot").resolve("plugins");
        return new PluginBundleRegistry(userPluginsRoot, workspacePlugins);
    }

    private static List<RootSpec> deduplicateRoots(List<RootSpec> input) {
        if (input == null || input.isEmpty()) {
            return List.of();
        }
        List<RootSpec> result = new ArrayList<>();
        Set<Path> seen = new LinkedHashSet<>();
        for (RootSpec root : input) {
            if (root != null && seen.add(root.directory())) {
                result.add(root);
            }
        }
        return List.copyOf(result);
    }

    public List<RootSpec> roots() {
        return roots;
    }

    /** 扫描所有配置根目录返回已安装插件包（工作区优先，同名去重，按插件 id 排序）。 */
    public List<PluginBundle> list() {
        Map<String, PluginBundle> byId = new LinkedHashMap<>();
        for (RootSpec root : roots) {
            scanRoot(root, byId);
        }
        return byId.values().stream().sorted(Comparator.comparing(PluginBundle::id)).toList();
    }

    /** 按 id 查询已安装插件包详情。 */
    public Optional<PluginBundle> inspect(String id) {
        if (!PluginManifest.isValidId(id)) {
            return Optional.empty();
        }
        return list().stream().filter(bundle -> bundle.id().equals(id)).findFirst();
    }

    /** 安装本地目录插件包到默认作用域（优先工作区，无工作区则用户级），同名已存在时拒绝覆盖。 */
    public PluginBundle install(Path sourceDir) {
        return install(sourceDir, defaultScope(), false);
    }

    /** 安装本地目录插件包到指定作用域；全程防符号链接与路径穿越，采用同根暂存后原子落位。 */
    public synchronized PluginBundle install(Path sourceDir, String targetScope, boolean overwrite) {
        Checks.isNotNull(sourceDir, () -> new IllegalArgumentException("插件源目录不能为空"));
        Path normalizedSource = sourceDir.toAbsolutePath().normalize();
        Checks.isTrue(!Files.isSymbolicLink(normalizedSource),
            () -> new IllegalArgumentException("插件源目录不允许是符号链接：" + normalizedSource));
        Checks.isTrue(Files.isDirectory(normalizedSource, LinkOption.NOFOLLOW_LINKS),
            () -> new IllegalArgumentException("插件源目录不存在或不是目录：" + normalizedSource));

        PluginManifest manifest = loadManifestOrThrow(normalizedSource.resolve(PluginManifest.FILE_NAME));
        RootSpec root = resolveTargetRoot(targetScope);
        Path targetDir = resolveChildDirectory(root.directory(), manifest.id());
        Path realSource = realPathOrNormalized(normalizedSource);
        Checks.isTrue(!targetDir.startsWith(realSource) && !realSource.startsWith(targetDir),
            () -> new IllegalArgumentException("插件安装目标目录与源目录存在包含关系，已拒绝安装"));
        if (Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS) && !overwrite) {
            throw new IllegalArgumentException("插件已存在：" + manifest.id() + "（如需覆盖请先卸载或启用覆盖选项）");
        }

        try {
            Files.createDirectories(root.directory());
            Path stageDir = Files.createTempDirectory(root.directory(), ".install-" + manifest.id() + "-");
            try {
                copyDirectorySafely(realSource, stageDir);
                syncDisabledMarker(stageDir, manifest.enabled());
                if (Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS)) {
                    FileTrees.delete(targetDir);
                }
                Files.move(stageDir, targetDir, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException | RuntimeException e) {
                FileTrees.deleteBestEffort(stageDir);
                throw e;
            }
            Instant now = Instant.now();
            updateStoredState(root.directory(), manifest.id(),
                new StoredState(manifest.enabled(), now, realSource.toString()));
            return buildBundle(root, targetDir, manifest,
                new StoredState(manifest.enabled(), now, realSource.toString()));
        } catch (IOException e) {
            throw new UncheckedIOException("安装插件包失败：" + manifest.id(), e);
        }
    }

    public PluginBundle enable(String id) {
        return setEnabled(id, true);
    }

    public PluginBundle disable(String id) {
        return setEnabled(id, false);
    }

    /** 切换已安装插件包的启停态，同步写入 {@code plugins-state.json} 与 {@code .disabled} 标记。 */
    public synchronized PluginBundle setEnabled(String id, boolean enabled) {
        validateId(id);
        LocatedBundle located =
            locateBundle(id, null).orElseThrow(() -> new IllegalArgumentException("未找到已安装的插件：" + id));
        try {
            syncDisabledMarker(located.dir(), enabled);
            StoredState prev = loadRootStates(located.root().directory()).get(id);
            Instant installedAt =
                prev != null && prev.installedAt() != null ? prev.installedAt() : readLastModified(located.dir());
            String sourcePath = prev == null ? "" : Copies.trimmed(prev.sourcePath());
            StoredState updated = new StoredState(enabled, installedAt, sourcePath);
            updateStoredState(located.root().directory(), id, updated);
            return buildBundle(located.root(), located.dir(), located.manifest(), updated);
        } catch (IOException e) {
            throw new UncheckedIOException("更新插件启停状态失败：" + id, e);
        }
    }

    /** 安全卸载指定插件包：严格校验目录边界、拒绝穿透符号链接并清理状态记录。 */
    public synchronized boolean uninstall(String id) {
        return uninstall(id, null);
    }

    public synchronized boolean uninstall(String id, String scope) {
        validateId(id);
        LocatedBundle located = locateBundle(id, scope).orElse(null);
        if (located == null) {
            return false;
        }
        Path target = resolveChildDirectory(located.root().directory(), id);
        Checks.isTrue(!Files.isSymbolicLink(target), () -> new IllegalArgumentException("拒绝卸载符号链接插件目录：" + id));
        try {
            FileTrees.delete(target);
            removeStoredState(located.root().directory(), id);
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException("卸载插件失败：" + id, e);
        }
    }

    /** 返回所有已启用插件包的有效技能根目录（供 {@code SkillCatalog} 扫描）。 */
    public List<Path> activeSkillDirs() {
        return activeBundles().stream().flatMap(b -> b.components().skillDirs().stream()).toList();
    }

    /** 返回所有已启用插件包的代理定义目录（供 {@code AgentProfileCatalog} 扫描）。 */
    public List<Path> activeAgentDirs() {
        return activeBundles().stream().flatMap(b -> b.agentDirs().stream()).distinct().toList();
    }

    /** 返回所有已启用插件包的代理定义 {@code .md} 文件列表。 */
    public List<Path> activeAgentFiles() {
        return activeBundles().stream().flatMap(b -> b.components().agentFiles().stream()).toList();
    }

    /** 返回所有已启用插件包的规则 {@code .md} 文件列表。 */
    public List<Path> activeRuleFiles() {
        return activeBundles().stream().flatMap(b -> b.components().ruleFiles().stream()).toList();
    }

    /** 返回所有已启用插件包的 {@code mcp.json} 配置文件列表。 */
    public List<Path> activeMcpConfigFiles() {
        return activeBundles().stream().flatMap(b -> b.components().mcpConfigFiles().stream()).toList();
    }

    /** 返回所有已启用插件包的 {@code hooks.json} 配置文件列表。 */
    public List<Path> activeHookFiles() {
        return activeBundles().stream().flatMap(b -> b.components().hookFiles().stream()).toList();
    }

    /** 返回所有已启用插件包中含 {@code manifest.json} 的外部工具目录列表。 */
    public List<Path> activeToolDirs() {
        return activeBundles().stream().flatMap(b -> b.components().toolDirs().stream()).toList();
    }

    public List<PluginBundle> activeBundles() {
        return list().stream().filter(PluginBundle::enabled).toList();
    }

    private void scanRoot(RootSpec root, Map<String, PluginBundle> byId) {
        if (!Files.isDirectory(root.directory())) {
            return;
        }
        Map<String, StoredState> states = loadRootStates(root.directory());
        List<Path> children;
        try (Stream<Path> stream = Files.list(root.directory())) {
            children = stream.filter(path -> !Files.isSymbolicLink(path))
                .filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                .filter(path -> !path.getFileName().toString().startsWith("."))
                .sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
        } catch (IOException e) {
            log.warn("扫描插件根目录失败（{}）：{}", root.directory(), e.getMessage());
            return;
        }
        for (Path dir : children) {
            Path manifestFile = dir.resolve(PluginManifest.FILE_NAME);
            if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            try {
                PluginManifest manifest = PluginManifest.load(manifestFile);
                if (!dir.getFileName().toString().equals(manifest.id())) {
                    log.warn("跳过目录名与 plugin.json id 不一致的插件包：dir={}, id={}", dir, manifest.id());
                    continue;
                }
                if (byId.containsKey(manifest.id())) {
                    continue;
                }
                byId.put(manifest.id(), buildBundle(root, dir, manifest, states.get(manifest.id())));
            } catch (IOException | RuntimeException e) {
                log.warn("忽略无效插件包（{}）：{}", dir, e.getMessage());
            }
        }
    }

    private PluginBundle buildBundle(RootSpec root, Path dir, PluginManifest manifest, StoredState stored) {
        boolean markerDisabled = Files.exists(dir.resolve(DISABLED_MARKER), LinkOption.NOFOLLOW_LINKS);
        boolean enabled;
        if (stored != null && stored.enabled() != null) {
            enabled = stored.enabled() && !markerDisabled;
        } else {
            enabled = manifest.enabled() && !markerDisabled;
        }
        Instant installedAt =
            stored != null && stored.installedAt() != null ? stored.installedAt() : readLastModified(dir);
        String sourcePath = stored == null ? "" : Copies.trimmed(stored.sourcePath());
        PluginBundle.ComponentInventory inventory = inspectComponents(dir, manifest.components());
        return new PluginBundle(manifest, dir, root.scope(), enabled, installedAt, sourcePath, inventory);
    }

    private static PluginBundle.ComponentInventory inspectComponents(Path rootDir,
        PluginManifest.Components components) {
        Path skillsRoot = safeResolveInside(rootDir, components.skillsDir());
        List<Path> skillDirs = List.of();
        int skillCount = 0;
        if (skillsRoot != null && isSafeDir(skillsRoot)) {
            skillCount = countSkills(skillsRoot);
            if (skillCount > 0) {
                skillDirs = List.of(skillsRoot);
            }
        }
        List<Path> agentFiles = listMarkdownFiles(safeResolveInside(rootDir, components.agentsDir()));
        List<Path> ruleFiles = listMarkdownFiles(safeResolveInside(rootDir, components.rulesDir()));
        List<Path> mcpFiles = singleRegularFile(safeResolveInside(rootDir, components.mcpConfig()));
        List<Path> hookFiles = singleRegularFile(safeResolveInside(rootDir, components.hooksConfig()));
        List<Path> toolDirs = discoverToolDirs(safeResolveInside(rootDir, components.toolsDir()));
        return new PluginBundle.ComponentInventory(skillDirs, agentFiles, ruleFiles, mcpFiles, hookFiles, toolDirs,
            skillCount);
    }

    private static int countSkills(Path skillsRoot) {
        if (Files.isRegularFile(skillsRoot.resolve("SKILL.md"), LinkOption.NOFOLLOW_LINKS)) {
            return 1;
        }
        try (Stream<Path> entries = Files.list(skillsRoot)) {
            return (int)entries.filter(PluginBundleRegistry::isSafeDir)
                .filter(dir -> Files.isRegularFile(dir.resolve("SKILL.md"), LinkOption.NOFOLLOW_LINKS)).count();
        } catch (IOException e) {
            log.warn("统计插件技能目录失败（{}）：{}", skillsRoot, e.getMessage());
            return 0;
        }
    }

    private static List<Path> listMarkdownFiles(Path dir) {
        if (dir == null || !isSafeDir(dir)) {
            return List.of();
        }
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.filter(path -> !Files.isSymbolicLink(path))
                .filter(path -> Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                .filter(path -> path.getFileName().toString().endsWith(".md"))
                .sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
        } catch (IOException e) {
            log.warn("扫描插件 Markdown 组件失败（{}）：{}", dir, e.getMessage());
            return List.of();
        }
    }

    private static List<Path> singleRegularFile(Path file) {
        if (file == null || Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        return List.of(file);
    }

    private static List<Path> discoverToolDirs(Path toolsRoot) {
        if (toolsRoot == null || !isSafeDir(toolsRoot)) {
            return List.of();
        }
        List<Path> found = new ArrayList<>();
        if (Files.isRegularFile(toolsRoot.resolve(EXTERNAL_TOOL_MANIFEST), LinkOption.NOFOLLOW_LINKS)) {
            found.add(toolsRoot);
        }
        try (Stream<Path> entries = Files.list(toolsRoot)) {
            entries.filter(PluginBundleRegistry::isSafeDir)
                .filter(dir -> Files.isRegularFile(dir.resolve(EXTERNAL_TOOL_MANIFEST), LinkOption.NOFOLLOW_LINKS))
                .sorted(Comparator.comparing(path -> path.getFileName().toString())).forEach(found::add);
        } catch (IOException e) {
            log.warn("扫描插件工具目录失败（{}）：{}", toolsRoot, e.getMessage());
        }
        return List.copyOf(found);
    }

    private static boolean isSafeDir(Path dir) {
        return !Files.isSymbolicLink(dir) && Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS);
    }

    private static Path safeResolveInside(Path rootDir, String relativePath) {
        Path resolved = rootDir.resolve(relativePath).toAbsolutePath().normalize();
        return resolved.startsWith(rootDir) ? resolved : null;
    }

    private static void copyDirectorySafely(Path sourceRoot, Path targetRoot) throws IOException {
        Path normalizedTarget = targetRoot.toAbsolutePath().normalize();
        AtomicInteger fileCount = new AtomicInteger();
        AtomicLong totalBytes = new AtomicLong();
        Files.walkFileTree(sourceRoot, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Checks.isTrue(!Files.isSymbolicLink(dir),
                    () -> new IllegalArgumentException("插件包内不允许包含符号链接目录：" + dir.getFileName()));
                Path relative = sourceRoot.relativize(dir);
                Path dest = normalizedTarget.resolve(relative).normalize();
                Checks.isTrue(dest.startsWith(normalizedTarget),
                    () -> new IllegalArgumentException("检测到非法目录路径穿越：" + relative));
                Files.createDirectories(dest);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Checks.isTrue(!Files.isSymbolicLink(file) && !attrs.isSymbolicLink(),
                    () -> new IllegalArgumentException("插件包内不允许包含符号链接文件：" + file.getFileName()));
                Checks.isTrue(fileCount.incrementAndGet() <= MAX_COPY_FILES,
                    () -> new IllegalArgumentException("插件包文件数超过上限 " + MAX_COPY_FILES));
                Checks.isTrue(totalBytes.addAndGet(attrs.size()) <= MAX_COPY_BYTES,
                    () -> new IllegalArgumentException("插件包总大小超过 32 MiB 上限"));
                Path relative = sourceRoot.relativize(file);
                Path dest = normalizedTarget.resolve(relative).normalize();
                Checks.isTrue(dest.startsWith(normalizedTarget),
                    () -> new IllegalArgumentException("检测到非法文件路径穿越：" + relative));
                Files.copy(file, dest, StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private record LocatedBundle(RootSpec root, Path dir, PluginManifest manifest) {
    }

    private Optional<LocatedBundle> locateBundle(String id, String scope) {
        String normalizedScope = Copies.trimmed(scope);
        for (RootSpec root : roots) {
            if (!normalizedScope.isEmpty() && !root.scope().equals(normalizedScope)) {
                continue;
            }
            Path candidate = resolveChildDirectory(root.directory(), id);
            Path manifestFile = candidate.resolve(PluginManifest.FILE_NAME);
            if (!isSafeDir(candidate) || !Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            try {
                PluginManifest manifest = PluginManifest.load(manifestFile);
                if (manifest.id().equals(id)) {
                    return Optional.of(new LocatedBundle(root, candidate, manifest));
                }
            } catch (IOException | RuntimeException e) {
                log.warn("读取插件包清单失败（{}）：{}", candidate, e.getMessage());
            }
        }
        return Optional.empty();
    }

    private RootSpec resolveTargetRoot(String targetScope) {
        Checks.isTrue(!roots.isEmpty(), () -> new IllegalStateException("未配置任何插件安装根目录"));
        String normalized = Copies.trimmed(targetScope);
        if (normalized.isEmpty()) {
            return roots.getFirst();
        }
        return roots.stream().filter(root -> root.scope().equals(normalized)).findFirst()
            .orElseThrow(() -> new IllegalArgumentException("不支持的插件安装作用域：" + normalized));
    }

    private String defaultScope() {
        return roots.isEmpty() ? PluginBundle.SCOPE_USER : roots.getFirst().scope();
    }

    private static Path resolveChildDirectory(Path rootDir, String id) {
        validateId(id);
        Path normalizedRoot = rootDir.toAbsolutePath().normalize();
        Path child = normalizedRoot.resolve(id).toAbsolutePath().normalize();
        Checks.isTrue(child.startsWith(normalizedRoot) && normalizedRoot.equals(child.getParent()),
            () -> new IllegalArgumentException("插件目录越界：" + id));
        return child;
    }

    private static void validateId(String id) {
        Checks.isTrue(PluginManifest.isValidId(id), () -> new IllegalArgumentException("非法的插件 id：" + id));
    }

    private static PluginManifest loadManifestOrThrow(Path manifestFile) {
        try {
            return PluginManifest.load(manifestFile);
        } catch (IOException e) {
            throw new IllegalArgumentException("缺少或无法读取 plugin.json：" + e.getMessage(), e);
        }
    }

    private static Path realPathOrNormalized(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            log.warn("解析插件路径 realpath 失败，退回规范化路径（{}）：{}", path, e.getMessage());
            return path.toAbsolutePath().normalize();
        }
    }

    private static Instant readLastModified(Path dir) {
        try {
            return Files.getLastModifiedTime(dir, LinkOption.NOFOLLOW_LINKS).toInstant();
        } catch (IOException e) {
            log.debug("读取插件目录修改时间失败（{}）：{}", dir, e.getMessage());
            return Instant.EPOCH;
        }
    }

    private static void syncDisabledMarker(Path bundleDir, boolean enabled) throws IOException {
        Path marker = bundleDir.resolve(DISABLED_MARKER);
        if (enabled) {
            Files.deleteIfExists(marker);
        } else {
            FileTrees.writeAtomic(marker, "disabled\n");
        }
    }

    private Map<String, StoredState> loadRootStates(Path rootDir) {
        Path stateFile = rootDir.resolve(STATE_FILE);
        if (!Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return Map.of();
        }
        try {
            JsonNode root = Jsons.readTree(Files.readString(stateFile, StandardCharsets.UTF_8));
            JsonNode plugins = root == null ? null : root.path("plugins");
            if (plugins == null || !plugins.isObject()) {
                return Map.of();
            }
            Map<String, StoredState> states = new LinkedHashMap<>();
            for (String key : plugins.propertyNames()) {
                JsonNode item = plugins.path(key);
                if (!item.isObject()) {
                    continue;
                }
                Boolean enabled =
                    item.has("enabled") && item.path("enabled").isBoolean() ? item.path("enabled").asBoolean() : null;
                Instant installedAt = parseInstant(item.path("installedAt").asString(""));
                String sourcePath = item.path("sourcePath").asString("");
                states.put(key, new StoredState(enabled, installedAt, sourcePath));
            }
            return states;
        } catch (IOException | RuntimeException e) {
            log.warn("读取插件状态文件失败（{}）：{}", stateFile, e.getMessage());
            return Map.of();
        }
    }

    private void updateStoredState(Path rootDir, String id, StoredState state) throws IOException {
        Map<String, StoredState> states = new LinkedHashMap<>(loadRootStates(rootDir));
        states.put(id, state);
        writeRootStates(rootDir, states);
    }

    private void removeStoredState(Path rootDir, String id) throws IOException {
        Path stateFile = rootDir.resolve(STATE_FILE);
        if (!Files.isRegularFile(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        Map<String, StoredState> states = new LinkedHashMap<>(loadRootStates(rootDir));
        if (states.remove(id) != null) {
            writeRootStates(rootDir, states);
        }
    }

    private static void writeRootStates(Path rootDir, Map<String, StoredState> states) throws IOException {
        ObjectNode root = Jsons.mapper().createObjectNode();
        ObjectNode plugins = root.putObject("plugins");
        states.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            ObjectNode node = plugins.putObject(entry.getKey());
            StoredState value = entry.getValue();
            if (value.enabled() != null) {
                node.put("enabled", value.enabled());
            }
            if (value.installedAt() != null) {
                node.put("installedAt", value.installedAt().toString());
            }
            if (value.sourcePath() != null && !value.sourcePath().isEmpty()) {
                node.put("sourcePath", value.sourcePath());
            }
        });
        String json = Jsons.mapper().writerWithDefaultPrettyPrinter().writeValueAsString(root) + "\n";
        FileTrees.writeAtomic(rootDir.resolve(STATE_FILE), json);
    }

    private static Instant parseInstant(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            return Instant.parse(text.strip());
        } catch (RuntimeException e) {
            log.debug("忽略非法时间戳（{}）：{}", text, e.getMessage());
            return null;
        }
    }
}
