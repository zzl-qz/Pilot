package com.pilot.server.ext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.plugin.PluginBundle;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.plugin.ExternalPluginTool;
import com.pilot.kit.ext.PluginHost;
import com.pilot.kit.ext.PluginManifest;
import com.pilot.kit.ext.PluginToolSpec;
import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.Jsons;
import com.pilot.server.plugin.PluginBundleService;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 跨进程扩展插件宿主服务：管理 {@link PluginHost} 生命周期、全局插件发现、
 * 运行时动态热加载/卸载，以及按工作区信任隔离向工作区工具工厂导出 {@link ExternalPluginTool}。
 */
@Service
@Slf4j
public class ExternalPluginService implements AutoCloseable {

    public record ToolSummary(String toolName, String rawName, String description, boolean readOnly) {
        static ToolSummary from(PluginToolSpec spec) {
            String full = "ext_" + spec.getPluginId().replace('-', '_') + "_" + spec.getName();
            return new ToolSummary(full, spec.getName(), spec.getDescription(), spec.isReadOnly());
        }
    }

    public record PluginSummary(String id, String version, boolean alive, List<String> permissions,
        List<ToolSummary> tools) {
        static PluginSummary from(PluginHost.LoadedPlugin loaded) {
            PluginManifest manifest = loaded.getManifest();
            return new PluginSummary(manifest.getId(), manifest.getVersion(), loaded.isAlive(),
                manifest.getPermissions(), loaded.getTools().stream().map(ToolSummary::from).toList());
        }
    }

    public record Snapshot(List<PluginSummary> plugins, Map<String, String> errors) {
    }

    private final Path globalPluginsDir; // 全局插件扫描目录
    private final PluginHost host; // 底层跨进程插件宿主
    private final PluginTrustStore trustStore; // 工作区插件指纹信任存储
    private final Map<String, String> loadErrors = new ConcurrentHashMap<>(); // 最近一次插件加载或信任阻断错误
    private final Set<Path> discoveredBundleToolDirs = ConcurrentHashMap.newKeySet(); // 已扫描过的插件包工具目录
    private final Set<String> globalPluginIds = ConcurrentHashMap.newKeySet(); // 全局已加载插件 ID
    private final Set<String> userBundlePluginIds = ConcurrentHashMap.newKeySet(); // 用户级插件包外部工具 ID
    private final Map<String, Set<String>> workspacePluginIds = new ConcurrentHashMap<>(); // 各工作区当前活跃插件 ID
    private volatile boolean globalDiscovered; // 是否已完成首次全局目录扫描
    private PluginBundleService pluginBundles; // 可选装配的插件包服务

    @Autowired
    public ExternalPluginService(PilotDataDir dataDir, ObjectMapper mapper,
        @Value("${pilot.plugins.allowed-permissions:read_only}") String allowedPermissions) {
        this(Checks.isNotNull(dataDir, "PilotDataDir 不能为空").file("plugins"), dataDir.file("plugin-trust.json"),
            mapper, parsePermissions(allowedPermissions));
    }

    public ExternalPluginService(Path globalPluginsDir, ObjectMapper mapper, Set<String> allowedPermissions) {
        this(globalPluginsDir, defaultTrustFile(globalPluginsDir), mapper, allowedPermissions);
    }

    public ExternalPluginService(Path globalPluginsDir, Path trustFile, ObjectMapper mapper,
        Set<String> allowedPermissions) {
        this.globalPluginsDir = Checks.isNotNull(globalPluginsDir, "全局插件目录不能为空");
        this.trustStore = new PluginTrustStore(trustFile);
        this.host = ExternalPluginTool.createHost(mapper, allowedPermissions,
            () -> EnvironmentSanitizer.defaults().inherit(System.getenv()));
    }

    /** 可选挂载插件包服务：已启用插件包的 {@code tools/} 目录会在工作区工具装配时按作用域与信任策略发现。 */
    @Autowired(required = false)
    public void setPluginBundles(PluginBundleService pluginBundles) {
        this.pluginBundles = pluginBundles;
    }

    /** 懒扫描数据目录下的全局插件（{@code <dataDir>/plugins/<name>/manifest.json}）。 */
    public synchronized void discoverGlobalOnce() {
        if (globalDiscovered) {
            return;
        }
        globalDiscovered = true;
        discoverInDirectory(globalPluginsDir);
    }

    /** 扫描指定目录下的子目录清单并加载；单个插件失败只记入错误表，不影响宿主与其他插件。 */
    public synchronized void discoverInDirectory(Path rootDir) {
        if (rootDir == null || !Files.isDirectory(rootDir)) {
            return;
        }
        try (Stream<Path> entries = Files.list(rootDir)) {
            List<Path> manifests = entries.filter(Files::isDirectory).map(dir -> dir.resolve("manifest.json"))
                .filter(Files::isRegularFile).sorted().toList();
            loadGlobalManifests(manifests);
        } catch (IOException e) {
            log.warn("扫描插件目录失败（{}）：{}", rootDir, e.getMessage());
        }
    }

    private void loadGlobalManifests(List<Path> manifests) {
        for (Path manifest : manifests) {
            String pluginId = loadManifestEntry(manifest, manifest.getParent(), "外部插件");
            if (pluginId != null) globalPluginIds.add(pluginId);
        }
    }

    /** 显式批准指定工作区内的某个外部工具插件清单，后续会话加载时允许启动。 */
    public synchronized String trustWorkspacePlugin(Path workspace, Path manifestPath) throws IOException {
        Checks.isNotNull(workspace, "工作区路径不能为空");
        Checks.isNotNull(manifestPath, "插件清单路径不能为空");
        String fingerprint = PluginTrustStore.fingerprint(manifestPath);
        trustStore.trust(workspace, fingerprint);
        loadErrors.clear();
        return fingerprint;
    }

    /** 撤销指定工作区的全部外部插件信任，并卸载该工作区当前已加载的插件子进程。 */
    public synchronized void revokeWorkspaceTrust(Path workspace) {
        if (workspace == null) {
            return;
        }
        trustStore.revokeWorkspace(workspace);
        Set<String> removed = workspacePluginIds.remove(PluginTrustStore.workspaceKey(workspace));
        if (removed != null) {
            for (String pluginId : removed) {
                unloadIfUnused(pluginId);
            }
        }
    }

    /** 动态加载或热重载指定清单的外部插件（无需重启服务）。 */
    public synchronized PluginSummary load(Path manifestPath, Path workdir) throws IOException {
        Checks.isNotNull(manifestPath, "插件清单路径不能为空");
        Path normalized = manifestPath.toAbsolutePath().normalize();
        Path effectiveWorkdir = workdir == null ? normalized.getParent() : workdir.toAbsolutePath().normalize();
        PluginHost.LoadedPlugin loaded = host.loadFromManifest(normalized, effectiveWorkdir);
        globalPluginIds.add(loaded.getManifest().getId());
        loadErrors.remove(loaded.getManifest().getId());
        return PluginSummary.from(loaded);
    }

    /** 动态卸载指定外部插件并终止其子进程。 */
    public synchronized boolean unload(String pluginId) {
        if (pluginId == null || pluginId.isBlank()) {
            return false;
        }
        String trimmed = pluginId.strip();
        loadErrors.remove(trimmed);
        globalPluginIds.remove(trimmed);
        userBundlePluginIds.remove(trimmed);
        workspacePluginIds.values().forEach(set -> set.remove(trimmed));
        return host.unload(trimmed);
    }

    /** 发现并加载来自已启用插件包的外部工具目录（每个目录直接包含 {@code manifest.json}）。 */
    public synchronized void discoverToolDirs(List<Path> toolDirs) {
        if (toolDirs == null || toolDirs.isEmpty()) {
            return;
        }
        for (Path dir : toolDirs) {
            if (dir == null) {
                continue;
            }
            // 同一目录可能有几种写法，先统一成绝对路径，别把一个插件启动两次。
            Path normalized = dir.toAbsolutePath().normalize();
            Path manifest = normalized.resolve("manifest.json");
            if (!Files.isRegularFile(manifest) || !discoveredBundleToolDirs.add(normalized)) {
                continue;
            }
            String pluginId = loadManifestEntry(manifest, normalized, "插件包外部工具 ");
            if (pluginId != null) {
                userBundlePluginIds.add(pluginId);
            }
        }
    }

    /**
     * 导出当前工作区可使用的存活外部插件工具（全局插件 + 用户级插件包 + 经用户显式信任的当前工作区插件包）。
     * 未获信任的工作区 {@code .pilot/plugins/} 绝不自动拉起进程；其他工作区加载的插件工具不会串台到当前工作区。
     */
    public synchronized List<Tool> toolsForWorkspace(Path workspace) {
        discoverGlobalOnce();
        Set<String> allowed = new LinkedHashSet<>(globalPluginIds);
        if (pluginBundles != null && workspace != null) {
            reconcileBundleTools(workspace, allowed);
        } else {
            allowed.addAll(userBundlePluginIds);
        }
        return ExternalPluginTool.toolsOf(host, allowed);
    }

    public Snapshot snapshot() {
        discoverGlobalOnce();
        List<PluginSummary> plugins = host.loadedPlugins().stream().map(PluginSummary::from).toList();
        Map<String, String> errors = Collections.unmodifiableMap(new LinkedHashMap<>(loadErrors));
        return new Snapshot(plugins, errors);
    }

    @PreDestroy
    @Override
    public void close() {
        host.close();
    }

    /** 对照现在启用的插件包，把失效的工具撤下，再给这次会话列出可用工具。 */
    private void reconcileBundleTools(Path workspace, Set<String> allowed) {
        String wsKey = PluginTrustStore.workspaceKey(workspace);
        Set<String> expectedWorkspace = new LinkedHashSet<>();
        Set<String> expectedUser = new LinkedHashSet<>();

        // 按作用域收集当前应启用的外部工具，工作区级插件必须通过指纹信任校验
        List<PluginBundle> active = pluginBundles.activeBundles(workspace.toString());
        for (PluginBundle bundle : active) {
            collectBundleTools(workspace, bundle, expectedWorkspace, expectedUser);
        }

        // 卸载已下线或不再受信任的工作区/用户级插件子进程
        unloadStaleWorkspacePlugins(workspacePluginIds.put(wsKey, expectedWorkspace), expectedWorkspace);
        for (String staleUser : List.copyOf(userBundlePluginIds)) {
            if (!expectedUser.contains(staleUser)) {
                userBundlePluginIds.remove(staleUser);
                unloadIfUnused(staleUser);
            }
        }
        userBundlePluginIds.addAll(expectedUser);
        allowed.addAll(expectedUser);
        allowed.addAll(expectedWorkspace);
    }

    /** 工作区自带的工具先核对清单，用户没批准就不能启动。 */
    private void collectBundleTools(Path workspace, PluginBundle bundle, Set<String> expectedWorkspace,
        Set<String> expectedUser) {
        boolean workspaceScoped = PluginBundle.SCOPE_WORKSPACE.equals(bundle.scope());
        Set<String> target = workspaceScoped ? expectedWorkspace : expectedUser;
        for (Path dir : bundle.components().toolDirs()) {
            Path normalized = dir.toAbsolutePath().normalize();
            Path manifest = normalized.resolve("manifest.json");
            if (!Files.isRegularFile(manifest)) continue;
            if (workspaceScoped && !isTrustedWorkspaceManifest(workspace, bundle.id(), manifest)) continue;
            String pluginId = ensureBundleToolLoaded(normalized, manifest);
            if (pluginId != null) target.add(pluginId);
        }
    }

    /** 对比两次发现的插件，已移出当前工作区的还要确认其他地方没在用才能卸载。 */
    private void unloadStaleWorkspacePlugins(Set<String> previousWorkspace, Set<String> expectedWorkspace) {
        if (previousWorkspace == null) return;
        for (String stale : previousWorkspace) {
            if (expectedWorkspace.contains(stale)) continue;
            unloadIfUnused(stale);
        }
    }

    /** 加载失败也记下原因，其他插件还能接着加载。 */
    private String loadManifestEntry(Path manifest, Path workdir, String label) {
        try {
            PluginHost.LoadedPlugin loaded = host.loadFromManifest(manifest, workdir);
            String pluginId = loaded.getManifest().getId();
            // 这次加载成功了，清掉同一插件上次留下的报错。
            loadErrors.remove(pluginId);
            log.info("已加载{}{}@{}（{} 个工具）", label, pluginId, loaded.getManifest().getVersion(),
                loaded.getTools().size());
            return pluginId;
        } catch (IOException | RuntimeException e) {
            // 清单都没读出来时可能还不知道插件名，先用目录名记错。
            String key = workdir.getFileName().toString();
            loadErrors.put(key, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            log.warn("加载{}失败（{}）：{}", label, manifest, e.getMessage());
            return null;
        }
    }

    /** 只认可当前工作区批准过的这份清单，内容变了就需要重新确认。 */
    private boolean isTrustedWorkspaceManifest(Path workspace, String bundleId, Path manifest) {
        try {
            String fingerprint = PluginTrustStore.fingerprint(manifest);
            if (trustStore.isTrusted(workspace, fingerprint)) {
                return true;
            }
            loadErrors.put(bundleId, "工作区插件工具尚未获得用户信任，已阻止自动启动：" + manifest);
            log.warn("阻止未受信任的工作区外部插件自动启动：workspace={}, manifest={}", workspace, manifest);
            return false;
        } catch (IOException e) {
            loadErrors.put(bundleId, "读取工作区插件清单失败：" + e.getMessage());
            return false;
        }
    }

    /** 目录以前扫到过，里面的工具进程却可能已经退出了。 */
    private String ensureBundleToolLoaded(Path normalizedDir, Path manifest) {
        if (discoveredBundleToolDirs.add(normalizedDir)) {
            return loadManifestEntry(manifest, normalizedDir, "插件包外部工具 ");
        }
        try {
            PluginManifest parsed = PluginManifest.load(Jsons.mapper(), manifest);
            if (host.find(parsed.getId()).map(PluginHost.LoadedPlugin::isAlive).orElse(false)) {
                return parsed.getId();
            }
            return loadManifestEntry(manifest, normalizedDir, "插件包外部工具 ");
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** 其他工作区或全局配置还在用同一个插件时，保留它的进程。 */
    private void unloadIfUnused(String pluginId) {
        if (globalPluginIds.contains(pluginId) || userBundlePluginIds.contains(pluginId)) {
            return;
        }
        for (Set<String> active : workspacePluginIds.values()) {
            if (active.contains(pluginId)) {
                return;
            }
        }
        host.unload(pluginId);
    }

    private static Path defaultTrustFile(Path globalPluginsDir) {
        if (globalPluginsDir == null) {
            return null;
        }
        Path parent = globalPluginsDir.toAbsolutePath().normalize().getParent();
        return parent == null ? null : parent.resolve("plugin-trust.json");
    }

    private static Set<String> parsePermissions(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(raw.split(",")).map(String::strip).filter(s -> !s.isEmpty())
            .collect(Collectors.toUnmodifiableSet());
    }
}
