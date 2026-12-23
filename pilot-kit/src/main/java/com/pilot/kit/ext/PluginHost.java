package com.pilot.kit.ext;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.RpcResponse;
import lombok.Getter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 跨进程扩展插件宿主：负责动态加载、握手自省、工具调用与卸载隔离
 */
public class PluginHost implements AutoCloseable {

    @FunctionalInterface
    public interface ContractValidator {
        String validate(List<String> requires);
    }

    @FunctionalInterface
    public interface HostEnvProvider {
        Map<String, String> provide();
    }

    /**
     * 已加载插件运行实例
     */
    @Getter
    public static class LoadedPlugin {
        private final PluginManifest manifest;
        private final List<PluginToolSpec> tools;
        private final PluginProcess process;

        public LoadedPlugin(PluginManifest manifest, List<PluginToolSpec> tools, PluginProcess process) {
            this.manifest = manifest;
            this.tools = tools;
            this.process = process;
        }

        public boolean isAlive() {
            return process.isAlive();
        }
    }

    private final ObjectMapper mapper;
    private final ContractValidator contractValidator;
    private final Set<String> allowedPermissions;
    private final HostEnvProvider hostEnvProvider;
    private final Map<String, LoadedPlugin> loaded = new ConcurrentHashMap<>(); // 已加载插件表（key 为 pluginId）

    public PluginHost(ObjectMapper mapper, ContractValidator contractValidator, Set<String> allowedPermissions) {
        this(mapper, contractValidator, allowedPermissions, null);
    }

    public PluginHost(ObjectMapper mapper, ContractValidator contractValidator, Set<String> allowedPermissions,
                      HostEnvProvider hostEnvProvider) {
        this.mapper = Checks.isNotNull(mapper, "mapper 不能为空");
        this.contractValidator = contractValidator == null ? req -> null : contractValidator;
        this.allowedPermissions = Copies.set(allowedPermissions);
        this.hostEnvProvider = hostEnvProvider;
    }

    /**
     * 从 manifest.json 加载插件并完成 plugin.describe 握手
     */
    public LoadedPlugin loadFromManifest(Path manifestPath, Path workdir) throws IOException {
        PluginManifest manifest = PluginManifest.load(mapper, manifestPath);
        return load(manifest, workdir);
    }

    /**
     * 动态加载或热重载插件（同名插件会先平滑卸载旧实例）
     */
    public LoadedPlugin load(PluginManifest manifest, Path workdir) throws IOException {
        Checks.isNotNull(manifest, "manifest 不能为空");

        // 校验核心契约版本与权限白名单
        validateManifestAccess(manifest);

        // 启动插件子进程并执行握手自省
        Map<String, String> sanitizedEnv = hostEnvProvider == null ? null : hostEnvProvider.provide();
        PluginProcess proc = PluginProcess.start(manifest, workdir, mapper, sanitizedEnv);

        try {
            RpcResponse described = proc.call("plugin.describe", Map.of(),
                    Duration.ofSeconds(manifest.getTimeoutSeconds()));
            Checks.isTrue(!described.isError(),
                    () -> new IllegalStateException("插件 " + manifest.getId() + " 握手失败：" + described.getError().getMessage()));

            List<PluginToolSpec> tools = parseTools(manifest.getId(), described.getResult());
            LoadedPlugin instance = new LoadedPlugin(manifest, List.copyOf(tools), proc);
            LoadedPlugin previous = loaded.put(manifest.getId(), instance);
            if (previous != null) {
                previous.getProcess().close();
            }
            return instance;
        } catch (RuntimeException e) {
            proc.close();
            throw e;
        }
    }

    private void validateManifestAccess(PluginManifest manifest) {
        String contractError = contractValidator.validate(manifest.getRequires());
        Checks.isTrue(contractError == null || contractError.isBlank(),
                () -> new IllegalStateException("插件 " + manifest.getId() + " 契约不兼容：" + contractError));

        for (String perm : manifest.getPermissions()) {
            Checks.isTrue(allowedPermissions.contains(perm),
                    () -> new SecurityException("插件 " + manifest.getId() + " 请求了未授权权限：" + perm));
        }
    }

    /**
     * 调用指定插件的工具（超时或崩溃均隔离为当前调用异常，不影响其他插件）
     */
    public String callTool(String pluginId, String toolName, Map<String, Object> args) {
        LoadedPlugin plugin = Checks.isNotNull(loaded.get(pluginId),
                () -> new IllegalStateException("插件未加载：" + pluginId));

        Map<String, Object> callParams = Map.of(
                "name", toolName,
                "arguments", args == null ? Map.of() : args);
        RpcResponse response = plugin.getProcess().call(
                "tool.call", callParams, Duration.ofSeconds(plugin.getManifest().getTimeoutSeconds()));

        if (response.isError()) {
            return "ERROR: " + response.getError().getMessage();
        }
        Object result = response.getResult();
        if (result instanceof Map<?, ?> map && map.containsKey("text")) {
            return String.valueOf(map.get("text"));
        }
        return result == null ? "" : String.valueOf(result);
    }

    /**
     * 动态卸载插件并终止其子进程
     */
    public boolean unload(String pluginId) {
        LoadedPlugin removed = loaded.remove(pluginId);
        if (removed == null) {
            return false;
        }
        removed.getProcess().close();
        return true;
    }

    public Set<String> loadedPluginIds() {
        return Collections.unmodifiableSet(loaded.keySet());
    }

    public Optional<LoadedPlugin> find(String pluginId) {
        return Optional.ofNullable(pluginId == null ? null : loaded.get(pluginId));
    }

    public List<LoadedPlugin> loadedPlugins() {
        List<LoadedPlugin> list = new ArrayList<>(loaded.values());
        list.sort(Comparator.comparing(plugin -> plugin.getManifest().getId()));
        return List.copyOf(list);
    }

    public List<PluginToolSpec> listTools() {
        List<PluginToolSpec> all = new ArrayList<>();
        for (LoadedPlugin plugin : loaded.values()) {
            if (plugin.isAlive()) {
                all.addAll(plugin.getTools());
            }
        }
        return List.copyOf(all);
    }

    @SuppressWarnings("unchecked")
    private List<PluginToolSpec> parseTools(String pluginId, Object result) {
        if (!(result instanceof Map<?, ?> map) || !(map.get("tools") instanceof List<?> rawTools)) {
            return List.of();
        }

        List<PluginToolSpec> specs = new ArrayList<>();
        for (Object item : rawTools) {
            if (!(item instanceof Map<?, ?> raw)) {
                continue;
            }
            String name = raw.get("name") == null ? "" : String.valueOf(raw.get("name")).strip();
            if (name.isEmpty()) {
                continue;
            }
            String desc = raw.get("description") == null ? "" : String.valueOf(raw.get("description"));
            boolean readOnly = Boolean.TRUE.equals(raw.get("readOnly"));
            Map<String, Object> params = raw.get("parameters") instanceof Map<?, ?> p
                    ? convertObjectMap((Map<Object, Object>) p)
                    : Map.of();
            specs.add(new PluginToolSpec(pluginId, name, desc, params, readOnly));
        }
        return specs;
    }

    private static Map<String, Object> convertObjectMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return copy;
    }

    @Override
    public void close() {
        for (String id : List.copyOf(loaded.keySet())) {
            unload(id);
        }
    }
}
