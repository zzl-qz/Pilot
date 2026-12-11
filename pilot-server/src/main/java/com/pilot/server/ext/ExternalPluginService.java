package com.pilot.server.ext;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.pilot.core.tool.Tool;
import com.pilot.core.tool.plugin.ExternalPluginTool;
import com.pilot.kit.ext.PluginHost;
import com.pilot.kit.ext.PluginManifest;
import com.pilot.kit.ext.PluginToolSpec;
import com.pilot.server.plugin.PluginBundleService;
import com.pilot.server.store.PilotDataDir;

import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 生产级跨进程扩展插件宿主服务（P6）：管理 {@link PluginHost} 生命周期、全局插件发现、
 * 运行时动态热加载/卸载，以及向 {@code WorkspaceToolFactory} 导出 {@link ExternalPluginTool}。
 */
@Service
@Slf4j
public final class ExternalPluginService implements AutoCloseable {
    public record ToolSummary(String toolName, String rawName, String description, boolean readOnly) {
        static ToolSummary from(PluginToolSpec spec) {
            String full = "ext_" + spec.pluginId().replace('-', '_') + "_" + spec.name();
            return new ToolSummary(full, spec.name(), spec.description(), spec.readOnly());
        }
    }

    public record PluginSummary(String id, String version, boolean alive, List<String> permissions,
        List<ToolSummary> tools) {
        static PluginSummary from(PluginHost.LoadedPlugin loaded) {
            PluginManifest manifest = loaded.manifest();
            return new PluginSummary(manifest.id(), manifest.version(), loaded.alive(), manifest.permissions(),
                loaded.tools().stream().map(ToolSummary::from).toList());
        }
    }

    public record Snapshot(List<PluginSummary> plugins, Map<String, String> errors) {
    }

    private final Path globalPluginsDir;
    private final PluginHost host;
    private final Map<String, String> loadErrors = new ConcurrentHashMap<>();
    private final Set<Path> discoveredBundleToolDirs = ConcurrentHashMap.newKeySet();
    private volatile boolean globalDiscovered;
    private PluginBundleService pluginBundles;

    @Autowired
    public ExternalPluginService(PilotDataDir dataDir, ObjectMapper mapper,
        @Value("${pilot.plugins.allowed-permissions:read_only}") String allowedPermissions) {
        this(dataDir.file("plugins"), mapper, parsePermissions(allowedPermissions));
    }

    public ExternalPluginService(Path globalPluginsDir, ObjectMapper mapper, Set<String> allowedPermissions) {
        this.globalPluginsDir = Objects.requireNonNull(globalPluginsDir, "globalPluginsDir must not be null");
        this.host = ExternalPluginTool.createHost(mapper, allowedPermissions);
    }

    /** 可选挂载插件包服务：已启用插件包的 {@code tools/} 目录会在工作区工具装配时自动发现。 */
    @Autowired(required = false)
    public void setPluginBundles(PluginBundleService pluginBundles) {
        this.pluginBundles = pluginBundles;
    }

    private static Set<String> parsePermissions(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(raw.split(",")).map(String::strip).filter(s -> !s.isEmpty())
            .collect(Collectors.toUnmodifiableSet());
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
            for (Path manifest : manifests) {
                loadManifestEntry(manifest, manifest.getParent(), "外部插件");
            }
        } catch (IOException e) {
            log.warn("扫描插件目录失败（{}）：{}", rootDir, e.getMessage());
        }
    }

    private void loadManifestEntry(Path manifest, Path workdir, String label) {
        try {
            PluginHost.LoadedPlugin loaded = host.loadFromManifest(manifest, workdir);
            loadErrors.remove(loaded.manifest().id());
            log.info("已加载{}{}@{}（{} 个工具）", label, loaded.manifest().id(), loaded.manifest().version(),
                loaded.tools().size());
        } catch (IOException | RuntimeException e) {
            String key = workdir.getFileName().toString();
            loadErrors.put(key, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            log.warn("加载{}失败（{}）：{}", label, manifest, e.getMessage());
        }
    }

    /** 动态加载或热重载指定清单的外部插件（无需重启服务）。 */
    public synchronized PluginSummary load(Path manifestPath, Path workdir) throws IOException {
        Objects.requireNonNull(manifestPath, "manifestPath must not be null");
        Path normalized = manifestPath.toAbsolutePath().normalize();
        Path effectiveWorkdir = workdir == null ? normalized.getParent() : workdir.toAbsolutePath().normalize();
        PluginHost.LoadedPlugin loaded = host.loadFromManifest(normalized, effectiveWorkdir);
        loadErrors.remove(loaded.manifest().id());
        return PluginSummary.from(loaded);
    }

    /** 动态卸载指定外部插件并终止其子进程。 */
    public synchronized boolean unload(String pluginId) {
        if (pluginId == null || pluginId.isBlank()) {
            return false;
        }
        loadErrors.remove(pluginId.strip());
        return host.unload(pluginId.strip());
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
            Path normalized = dir.toAbsolutePath().normalize();
            Path manifest = normalized.resolve("manifest.json");
            if (!Files.isRegularFile(manifest) || !discoveredBundleToolDirs.add(normalized)) {
                continue;
            }
            loadManifestEntry(manifest, normalized, "插件包外部工具 ");
        }
    }

    /** 导出当前存活外部插件的全部工具，供会话工具注册表按需启用。 */
    public List<Tool> toolsForWorkspace(Path workspace) {
        discoverGlobalOnce();
        if (pluginBundles != null) {
            discoverToolDirs(pluginBundles.activeToolDirs(workspace));
        }
        return ExternalPluginTool.toolsOf(host);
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
}
