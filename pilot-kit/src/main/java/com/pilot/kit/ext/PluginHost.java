package com.pilot.kit.ext;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import com.pilot.kit.wire.RpcResponse;

import tools.jackson.databind.ObjectMapper;

/**
 * 跨进程扩展插件宿主（P6）：支持在运行中动态加载、握手自省、调用工具与卸载插件，无需重启宿主进程。
 * 内置契约检查回调、权限白名单拦截与子进程崩溃隔离。
 */
public final class PluginHost implements AutoCloseable {
    public record LoadedPlugin(PluginManifest manifest, List<PluginToolSpec> tools, PluginProcess process) {
        public boolean alive() {
            return process.isAlive();
        }
    }

    private final ObjectMapper mapper;
    private final Function<List<String>, String> contractValidator;
    private final Set<String> allowedPermissions;
    private final Supplier<Map<String, String>> hostEnvSupplier;
    private final Map<String, LoadedPlugin> loaded = new ConcurrentHashMap<>();

    /**
     * @param mapper            JSON 序列化器
     * @param contractValidator 契约校验回调：传入 {@code manifest.requires()}，满足返回 null 或空白，否则返回错误原因
     * @param allowedPermissions 宿主允许授予的权限集合（为空时拒绝任何显式声明权限的插件）
     */
    public PluginHost(ObjectMapper mapper, Function<List<String>, String> contractValidator,
        Set<String> allowedPermissions) {
        this(mapper, contractValidator, allowedPermissions, null);
    }

    /**
     * @param hostEnvSupplier 可选的宿主环境变量筛选器（如 {@code EnvironmentSanitizer}），防止敏感密钥透传给外部插件进程
     */
    public PluginHost(ObjectMapper mapper, Function<List<String>, String> contractValidator,
        Set<String> allowedPermissions, Supplier<Map<String, String>> hostEnvSupplier) {
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        this.contractValidator = contractValidator == null ? req -> null : contractValidator;
        this.allowedPermissions = Copies.set(allowedPermissions);
        this.hostEnvSupplier = hostEnvSupplier;
    }

    /** 从 manifest.json 加载插件并完成 {@code plugin.describe} 握手。 */
    public LoadedPlugin loadFromManifest(Path manifestPath, Path workdir) throws IOException {
        PluginManifest manifest = PluginManifest.load(mapper, manifestPath);
        return load(manifest, workdir);
    }

    /** 动态加载或热重载插件（同名插件会先平滑卸载旧实例）。 */
    public LoadedPlugin load(PluginManifest manifest, Path workdir) throws IOException {
        Objects.requireNonNull(manifest, "manifest must not be null");
        String contractError = contractValidator.apply(manifest.requires());
        Checks.isTrue(contractError == null || contractError.isBlank(),
            () -> new IllegalStateException("插件 " + manifest.id() + " 契约不兼容：" + contractError));
        for (String perm : manifest.permissions()) {
            Checks.isTrue(allowedPermissions.contains(perm),
                () -> new SecurityException("插件 " + manifest.id() + " 请求了未授权权限：" + perm));
        }
        Map<String, String> sanitizedEnv = hostEnvSupplier == null ? null : hostEnvSupplier.get();
        PluginProcess proc = PluginProcess.start(manifest, workdir, mapper, sanitizedEnv);
        try {
            RpcResponse described =
                proc.call("plugin.describe", Map.of(), Duration.ofSeconds(manifest.timeoutSeconds()));
            Checks.isTrue(!described.isError(),
                () -> new IllegalStateException("插件 " + manifest.id() + " 握手失败：" + described.error().message()));
            List<PluginToolSpec> tools = parseTools(manifest.id(), described.result());
            LoadedPlugin instance = new LoadedPlugin(manifest, List.copyOf(tools), proc);
            LoadedPlugin previous = loaded.put(manifest.id(), instance);
            if (previous != null) {
                previous.process().close();
            }
            return instance;
        } catch (RuntimeException e) {
            proc.close();
            throw e;
        }
    }

    /** 调用指定插件的某个工具；超时或崩溃均被隔离为当前调用异常，不影响宿主与其他插件。 */
    public String callTool(String pluginId, String toolName, Map<String, Object> args) {
        LoadedPlugin plugin =
            Checks.isNotNull(loaded.get(pluginId), () -> new IllegalStateException("插件未加载：" + pluginId));
        RpcResponse response =
            plugin.process().call("tool.call", Map.of("name", toolName, "arguments", args == null ? Map.of() : args),
                Duration.ofSeconds(plugin.manifest().timeoutSeconds()));
        if (response.isError()) {
            return "ERROR: " + response.error().message();
        }
        Object result = response.result();
        if (result instanceof Map<?, ?> map && map.containsKey("text")) {
            return String.valueOf(map.get("text"));
        }
        return result == null ? "" : String.valueOf(result);
    }

    /** 动态卸载插件并终止其子进程，无需重启宿主。 */
    public boolean unload(String pluginId) {
        LoadedPlugin removed = loaded.remove(pluginId);
        if (removed == null) {
            return false;
        }
        removed.process().close();
        return true;
    }

    public Set<String> loadedPluginIds() {
        return Collections.unmodifiableSet(loaded.keySet());
    }

    public Optional<LoadedPlugin> find(String pluginId) {
        return Optional.ofNullable(pluginId == null ? null : loaded.get(pluginId));
    }

    public List<LoadedPlugin> loadedPlugins() {
        return loaded.values().stream().sorted(Comparator.comparing(p -> p.manifest().id())).toList();
    }

    public List<PluginToolSpec> listTools() {
        List<PluginToolSpec> all = new ArrayList<>();
        for (LoadedPlugin plugin : loaded.values()) {
            if (plugin.alive()) {
                all.addAll(plugin.tools());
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
            Map<String, Object> params =
                raw.get("parameters") instanceof Map<?, ?> p ? convertObjectMap((Map<Object, Object>)p) : Map.of();
            specs.add(new PluginToolSpec(pluginId, name, desc, params, readOnly));
        }
        return specs;
    }

    private static Map<String, Object> convertObjectMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        source.forEach((k, v) -> copy.put(String.valueOf(k), v));
        return copy;
    }

    @Override
    public void close() {
        for (String id : List.copyOf(loaded.keySet())) {
            unload(id);
        }
    }
}
