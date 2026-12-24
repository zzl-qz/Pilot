package com.pilot.core.plugin;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 插件五件套目录包注册表：扫描多级安装根目录（工作区优先于用户级），执行安全拷贝安装、启停持久化、
 * 限域卸载以及六类组件的活跃路径发现
 */
@Slf4j
public class PluginBundleRegistry {

    public static final String STATE_FILE = "plugins-state.json";
    public static final String DISABLED_MARKER = ".disabled";

    /**
     * 单个插件安装根目录及其作用域标签（列表靠前优先级更高，同名时工作区遮蔽用户级）
     */
    public record RootSpec(String scope, Path directory) {
        public RootSpec {
            scope = Copies.trimmedOr(scope, PluginBundle.SCOPE_USER);
            directory = Checks.isNotNull(directory, "directory 不能为空").toAbsolutePath().normalize();
        }
    }

    @Getter
    private static class LocatedBundle {
        private final RootSpec root; // 所属安装根目录
        private final Path dir; // 插件目录路径
        private final PluginManifest manifest; // 已解析清单

        LocatedBundle(RootSpec root, Path dir, PluginManifest manifest) {
            this.root = root;
            this.dir = dir;
            this.manifest = manifest;
        }
    }

    private final List<RootSpec> roots; // 按优先级降序排列的安装根目录列表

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

    /**
     * 按默认约定构建注册表：工作区 <workspace>/.pilot/plugins 优先于用户级 ~/.pilot/plugins
     */
    public static PluginBundleRegistry forWorkspace(Path workspace) {
        Path userHome = Path.of(System.getProperty("user.home", ".")).toAbsolutePath().normalize();
        return forWorkspace(userHome.resolve(".pilot").resolve("plugins"), workspace);
    }

    /**
     * 按指定用户根目录与可选工作区构建注册表（工作区目录固定为 <workspace>/.pilot/plugins）
     */
    public static PluginBundleRegistry forWorkspace(Path userPluginsRoot, Path workspace) {
        Path workspacePlugins = workspace == null
                ? null
                : workspace.toAbsolutePath().normalize().resolve(".pilot").resolve("plugins");
        return new PluginBundleRegistry(userPluginsRoot, workspacePlugins);
    }

    public List<RootSpec> roots() {
        return roots;
    }

    /**
     * 扫描所有配置根目录返回已安装插件包（工作区优先，同名去重，按插件 id 排序）
     */
    public List<PluginBundle> list() {
        Map<String, PluginBundle> byId = new LinkedHashMap<>();
        for (RootSpec root : roots) {
            scanRoot(root, byId);
        }
        return byId.values().stream().sorted(Comparator.comparing(PluginBundle::id)).toList();
    }

    /**
     * 按 id 查询已安装插件包详情
     */
    public Optional<PluginBundle> inspect(String id) {
        if (!PluginManifest.isValidId(id)) {
            return Optional.empty();
        }
        return list().stream().filter(bundle -> bundle.id().equals(id)).findFirst();
    }

    /**
     * 安装本地目录插件包到默认作用域（优先工作区，无工作区则用户级），同名已存在时拒绝覆盖
     */
    public PluginBundle install(Path sourceDir) {
        return install(sourceDir, defaultScope(), false);
    }

    /**
     * 安装本地目录插件包到指定作用域；全程防符号链接与路径穿越，采用同根暂存后原子落位
     */
    public synchronized PluginBundle install(Path sourceDir, String targetScope, boolean overwrite) {
        Checks.isNotNull(sourceDir, "插件源目录不能为空");
        Path normalizedSource = sourceDir.toAbsolutePath().normalize();
        Checks.isTrue(!Files.isSymbolicLink(normalizedSource), "插件源目录不允许是符号链接：" + normalizedSource);
        Checks.isTrue(Files.isDirectory(normalizedSource, LinkOption.NOFOLLOW_LINKS),
                "插件源目录不存在或不是目录：" + normalizedSource);

        // 1. 解析清单并校验目标目录与源目录不存在包含关系或冲突
        PluginManifest manifest = loadManifestOrThrow(normalizedSource.resolve(PluginManifest.FILE_NAME));
        RootSpec root = resolveTargetRoot(targetScope);
        Path targetDir = PluginBundleFiles.resolveChildDirectory(root.directory(), manifest.id());
        Path realSource = PluginBundleFiles.realPathOrNormalized(normalizedSource);
        Checks.isTrue(!targetDir.startsWith(realSource) && !realSource.startsWith(targetDir),
                "插件安装目标目录与源目录存在包含关系，已拒绝安装");
        Checks.isTrue(overwrite || !Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS),
                "插件已存在：" + manifest.id() + "（如需覆盖请先卸载或启用覆盖选项）");

        // 2. 同根暂存、安全拷贝、同步禁用标记并原子落位
        try {
            stageAndMoveBundle(root.directory(), realSource, targetDir, manifest);
            PluginStateStore.StoredState state =
                    new PluginStateStore.StoredState(manifest.enabled(), Instant.now(), realSource.toString());
            PluginStateStore.update(root.directory(), manifest.id(), state);
            return buildBundle(root, targetDir, manifest, state);
        } catch (IOException e) {
            throw new UncheckedIOException("安装插件包失败：" + manifest.id(), e);
        }
    }

    // 先在同一根目录下建临时暂存目录完成安全拷贝和禁用标记同步，最后原子移动就位；失败自动清理暂存
    private void stageAndMoveBundle(Path rootDir, Path realSource, Path targetDir, PluginManifest manifest)
            throws IOException {
        Files.createDirectories(rootDir);
        Path stageDir = Files.createTempDirectory(rootDir, ".install-" + manifest.id() + "-");
        try {
            PluginBundleFiles.copyDirectorySafely(realSource, stageDir);
            PluginStateStore.syncDisabledMarker(stageDir, manifest.enabled());
            if (Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS)) FileTrees.delete(targetDir);
            Files.move(stageDir, targetDir, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            FileTrees.deleteBestEffort(stageDir);
            throw e;
        }
    }

    public PluginBundle enable(String id) {
        return setEnabled(id, true);
    }

    public PluginBundle disable(String id) {
        return setEnabled(id, false);
    }

    /**
     * 切换已安装插件包的启停态，同步写入 plugins-state.json 与 .disabled 标记
     */
    public synchronized PluginBundle setEnabled(String id, boolean enabled) {
        PluginBundleFiles.validateId(id);
        LocatedBundle located = locateBundle(id, null)
                .orElseThrow(() -> new IllegalArgumentException("未找到已安装的插件：" + id));
        try {
            // 同时维护目录内的 .disabled 标记和根目录 plugins-state.json，保留原安装时间与来源路径
            PluginStateStore.syncDisabledMarker(located.getDir(), enabled);
            PluginStateStore.StoredState prev = PluginStateStore.loadAll(located.getRoot().directory()).get(id);
            Instant installedAt = prev != null && prev.getInstalledAt() != null
                    ? prev.getInstalledAt()
                    : PluginStateStore.readLastModified(located.getDir());
            String sourcePath = prev == null ? "" : Copies.trimmed(prev.getSourcePath());
            PluginStateStore.StoredState updated = new PluginStateStore.StoredState(enabled, installedAt, sourcePath);
            PluginStateStore.update(located.getRoot().directory(), id, updated);
            return buildBundle(located.getRoot(), located.getDir(), located.getManifest(), updated);
        } catch (IOException e) {
            throw new UncheckedIOException("更新插件启停状态失败：" + id, e);
        }
    }

    /**
     * 安全卸载指定插件包：严格校验目录边界、拒绝穿透符号链接并清理状态记录
     */
    public synchronized boolean uninstall(String id) {
        return uninstall(id, null);
    }

    // 按插件 id 和可选作用域卸载：删除前再验一次子目录边界和符号链接，防止删到根目录外
    public synchronized boolean uninstall(String id, String scope) {
        PluginBundleFiles.validateId(id);
        LocatedBundle located = locateBundle(id, scope).orElse(null);
        if (located == null) {
            return false;
        }

        // 先校验删除目标确属根目录直属真实子目录，再删文件树并清理状态表条目
        Path target = PluginBundleFiles.resolveChildDirectory(located.getRoot().directory(), id);
        Checks.isTrue(!Files.isSymbolicLink(target), "拒绝卸载符号链接插件目录：" + id);
        try {
            FileTrees.delete(target);
            PluginStateStore.remove(located.getRoot().directory(), id);
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException("卸载插件失败：" + id, e);
        }
    }

    public List<Path> activeSkillDirs() {
        return activeBundles().stream().flatMap(b -> b.components().skillDirs().stream()).toList();
    }

    public List<Path> activeAgentDirs() {
        return activeBundles().stream().flatMap(b -> b.agentDirs().stream()).distinct().toList();
    }

    public List<Path> activeAgentFiles() {
        return activeBundles().stream().flatMap(b -> b.components().agentFiles().stream()).toList();
    }

    public List<Path> activeRuleFiles() {
        return activeBundles().stream().flatMap(b -> b.components().ruleFiles().stream()).toList();
    }

    public List<Path> activeMcpConfigFiles() {
        return activeBundles().stream().flatMap(b -> b.components().mcpConfigFiles().stream()).toList();
    }

    public List<Path> activeHookFiles() {
        return activeBundles().stream().flatMap(b -> b.components().hookFiles().stream()).toList();
    }

    public List<Path> activeToolDirs() {
        return activeBundles().stream().flatMap(b -> b.components().toolDirs().stream()).toList();
    }

    public List<PluginBundle> activeBundles() {
        return list().stream().filter(PluginBundle::enabled).toList();
    }

    // 扫描单个安装根目录下的普通子目录（跳过隐藏目录、暂存目录和符号链接）并加载有效插件
    private void scanRoot(RootSpec root, Map<String, PluginBundle> byId) {
        if (!Files.isDirectory(root.directory())) {
            return;
        }

        // 一次读出该根目录的持久化启停表，然后按目录名排序逐个解析插件清单
        Map<String, PluginStateStore.StoredState> states = PluginStateStore.loadAll(root.directory());
        List<Path> children;
        try (Stream<Path> stream = Files.list(root.directory())) {
            children = stream.filter(path -> !Files.isSymbolicLink(path))
                    .filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(path -> !path.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            log.warn("扫描插件根目录失败（{}）：{}", root.directory(), e.getMessage());
            return;
        }

        for (Path dir : children) {
            scanPluginDir(root, dir, states, byId);
        }
    }

    // 解析单个插件子目录：校验目录名必须等于 manifest.id，且已由更高优先级根目录收录时直接让位
    private void scanPluginDir(RootSpec root, Path dir, Map<String, PluginStateStore.StoredState> states,
                               Map<String, PluginBundle> byId) {
        Path manifestFile = dir.resolve(PluginManifest.FILE_NAME);
        if (!Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)) return;

        // 目录名与 id 强制对齐，既防伪装遮蔽也让后续按 id 精准定位目录可靠
        try {
            PluginManifest manifest = PluginManifest.load(manifestFile);
            if (!dir.getFileName().toString().equals(manifest.id())) {
                log.warn("跳过目录名与 plugin.json id 不一致的插件包：dir={}, id={}", dir, manifest.id());
                return;
            }
            if (byId.containsKey(manifest.id())) return;
            byId.put(manifest.id(), buildBundle(root, dir, manifest, states.get(manifest.id())));
        } catch (IOException | RuntimeException e) {
            log.warn("忽略无效插件包（{}）：{}", dir, e.getMessage());
        }
    }

    // 合并清单默认值、plugins-state.json 覆写与 .disabled 标记（任一处禁用即生效），并清点六类组件
    private PluginBundle buildBundle(RootSpec root, Path dir, PluginManifest manifest,
                                     PluginStateStore.StoredState stored) {
        boolean markerDisabled = Files.exists(dir.resolve(DISABLED_MARKER), LinkOption.NOFOLLOW_LINKS);
        boolean enabled = (stored != null && stored.getEnabled() != null)
                ? stored.getEnabled() && !markerDisabled
                : manifest.enabled() && !markerDisabled;
        Instant installedAt = stored != null && stored.getInstalledAt() != null
                ? stored.getInstalledAt()
                : PluginStateStore.readLastModified(dir);
        String sourcePath = stored == null ? "" : Copies.trimmed(stored.getSourcePath());
        PluginBundle.ComponentInventory inventory = PluginBundleFiles.inspectComponents(dir, manifest.components());
        return new PluginBundle(manifest, dir, root.scope(), enabled, installedAt, sourcePath, inventory);
    }

    // 按优先级遍历根目录定位指定 id 的插件包（可选按 scope 过滤）
    private Optional<LocatedBundle> locateBundle(String id, String scope) {
        String normalizedScope = Copies.trimmed(scope);
        for (RootSpec root : roots) {
            if (!normalizedScope.isEmpty() && !root.scope().equals(normalizedScope)) continue;
            LocatedBundle match = locateBundleInRoot(root, id);
            if (match != null) return Optional.of(match);
        }
        return Optional.empty();
    }

    // 在单个根目录下按 id 直达对应子目录并复核 plugin.json 里的 id 匹配
    private LocatedBundle locateBundleInRoot(RootSpec root, String id) {
        Path candidate = PluginBundleFiles.resolveChildDirectory(root.directory(), id);
        Path manifestFile = candidate.resolve(PluginManifest.FILE_NAME);
        if (!PluginBundleFiles.isSafeDir(candidate)
                || !Files.isRegularFile(manifestFile, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }

        // 读出清单并核实声明的 id 与目录名一致，避免目录被手工改名后误删错插件
        try {
            PluginManifest manifest = PluginManifest.load(manifestFile);
            return manifest.id().equals(id) ? new LocatedBundle(root, candidate, manifest) : null;
        } catch (IOException | RuntimeException e) {
            log.warn("读取插件包清单失败（{}）：{}", candidate, e.getMessage());
            return null;
        }
    }

    // 解析目标安装作用域对应的根目录，未传 scope 时默认装到优先级最高的根目录
    private RootSpec resolveTargetRoot(String targetScope) {
        Checks.isTrue(!roots.isEmpty(), () -> new IllegalStateException("未配置任何插件安装根目录"));
        String normalized = Copies.trimmed(targetScope);
        if (normalized.isEmpty()) {
            return roots.getFirst();
        }
        return roots.stream()
                .filter(root -> root.scope().equals(normalized))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("不支持的插件安装作用域：" + normalized));
    }

    private String defaultScope() {
        return roots.isEmpty() ? PluginBundle.SCOPE_USER : roots.getFirst().scope();
    }

    // 按物理目录去重根目录列表（保留靠前的高优先级项），避免工作区恰好在用户目录下时扫两遍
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

    private static PluginManifest loadManifestOrThrow(Path manifestFile) {
        try {
            return PluginManifest.load(manifestFile);
        } catch (IOException e) {
            throw new IllegalArgumentException("缺少或无法读取 plugin.json：" + e.getMessage(), e);
        }
    }
}
