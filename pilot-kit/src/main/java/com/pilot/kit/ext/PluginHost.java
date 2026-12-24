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
 * 外部插件总管：负责按清单拉起插件子进程、发 plugin.describe 握手拿工具列表，以及后续转发调用和卸载清理
 */
public class PluginHost implements AutoCloseable {

    /**
     * 校验插件声明的依赖版本是否与当前宿主兼容，返回 null 或空白表示通过，否则返回不兼容原因
     */
    @FunctionalInterface
    public interface ContractValidator {
        String validate(List<String> requires);
    }

    /**
     * 给插件子进程提供脱敏后的宿主环境变量，避免把宿主敏感凭据直接透传给插件
     */
    @FunctionalInterface
    public interface HostEnvProvider {
        Map<String, String> provide();
    }

    /**
     * 已经启动并握手成功的插件运行实例，打包了清单、声明的工具列表和底层子进程句柄
     */
    @Getter
    public static class LoadedPlugin {
        private final PluginManifest manifest; // 插件清单配置
        private final List<PluginToolSpec> tools; // 握手上报的工具列表
        private final PluginProcess process; // 对应的子进程通信句柄

        public LoadedPlugin(PluginManifest manifest, List<PluginToolSpec> tools, PluginProcess process) {
            this.manifest = manifest;
            this.tools = tools;
            this.process = process;
        }

        public boolean isAlive() {
            return process.isAlive();
        }
    }

    private final ObjectMapper mapper; // JSON 编解码器
    private final ContractValidator contractValidator; // 插件契约版本校验器
    private final Set<String> allowedPermissions; // 宿主允许插件申请的权限白名单
    private final HostEnvProvider hostEnvProvider; // 可选的脱敏环境变量提供器，为 null 时直接继承宿主环境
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
     * 从磁盘 manifest.json 加载插件并完成 plugin.describe 握手
     */
    public LoadedPlugin loadFromManifest(Path manifestPath, Path workdir) throws IOException {
        PluginManifest manifest = PluginManifest.load(mapper, manifestPath);
        return load(manifest, workdir);
    }

    /**
     * 加载或热重载插件：校验通过后拉起子进程并握手拿工具；若是同名插件热重载，会顺手关掉老进程
     */
    public LoadedPlugin load(PluginManifest manifest, Path workdir) throws IOException {
        Checks.isNotNull(manifest, "manifest 不能为空");

        // 先检查核心契约版本和权限白名单，不合规直接拦下，不拉起子进程
        validateManifestAccess(manifest);

        // 拉起插件子进程；配了脱敏器就只传脱敏后的宿主环境变量
        Map<String, String> sanitizedEnv = hostEnvProvider == null ? null : hostEnvProvider.provide();
        PluginProcess proc = PluginProcess.start(manifest, workdir, mapper, sanitizedEnv);

        try {
            // 发 plugin.describe 握手，让插件报出自己提供了哪些工具
            RpcResponse described = proc.call("plugin.describe", Map.of(),
                    Duration.ofSeconds(manifest.getTimeoutSeconds()));
            Checks.isTrue(!described.isError(),
                    () -> new IllegalStateException("插件 " + manifest.getId() + " 握手失败：" + described.getError().getMessage()));

            // 解析工具清单并登记到本地表；如果之前已有同名旧实例，立刻关掉旧进程防泄漏
            List<PluginToolSpec> tools = parseTools(manifest.getId(), described.getResult());
            LoadedPlugin instance = new LoadedPlugin(manifest, List.copyOf(tools), proc);
            LoadedPlugin previous = loaded.put(manifest.getId(), instance);
            if (previous != null) previous.getProcess().close();
            return instance;
        } catch (RuntimeException e) {
            // 握手或解析失败时务必关掉刚拉起的子进程，避免残留僵尸进程
            proc.close();
            throw e;
        }
    }

    /**
     * 逐项核对插件的契约版本和权限申请，任何一项没过白名单就直接拒绝加载
     */
    private void validateManifestAccess(PluginManifest manifest) {
        // 先校验核心版本契约是否兼容
        String contractError = contractValidator.validate(manifest.getRequires());
        Checks.isTrue(contractError == null || contractError.isBlank(),
                () -> new IllegalStateException("插件 " + manifest.getId() + " 契约不兼容：" + contractError));

        // 再检查插件要的每一项权限是不是都在宿主白名单里
        for (String perm : manifest.getPermissions()) {
            Checks.isTrue(allowedPermissions.contains(perm),
                    () -> new SecurityException("插件 " + manifest.getId() + " 请求了未授权权限：" + perm));
        }
    }

    /**
     * 转发一次工具调用给指定插件；优先提取返回体里的 text 字段，超时或崩溃只影响这一次调用
     */
    public String callTool(String pluginId, String toolName, Map<String, Object> args) {
        // 插件没加载就直接报错，不发无效请求
        LoadedPlugin plugin = Checks.isNotNull(loaded.get(pluginId),
                () -> new IllegalStateException("插件未加载：" + pluginId));

        // 按插件协议拼好 tool.call 参数，按清单里配的超时秒数等响应
        Map<String, Object> callParams = Map.of(
                "name", toolName,
                "arguments", args == null ? Map.of() : args);
        RpcResponse response = plugin.getProcess().call(
                "tool.call", callParams, Duration.ofSeconds(plugin.getManifest().getTimeoutSeconds()));

        // 插件侧报业务错时统一转成 ERROR 文本；成功时优先解包 result.text
        if (response.isError()) return "ERROR: " + response.getError().getMessage();
        Object result = response.getResult();
        if (result instanceof Map<?, ?> map && map.containsKey("text")) return String.valueOf(map.get("text"));
        return result == null ? "" : String.valueOf(result);
    }

    /**
     * 卸载指定插件并关掉其子进程；原本没加载时返回 false
     */
    public boolean unload(String pluginId) {
        LoadedPlugin removed = loaded.remove(pluginId);
        if (removed == null) return false;
        removed.getProcess().close();
        return true;
    }

    public Set<String> loadedPluginIds() {
        return Collections.unmodifiableSet(loaded.keySet());
    }

    public Optional<LoadedPlugin> find(String pluginId) {
        return Optional.ofNullable(pluginId == null ? null : loaded.get(pluginId));
    }

    /**
     * 按 pluginId 排好序返回所有已加载插件，保证列表展示和日志顺序稳定
     */
    public List<LoadedPlugin> loadedPlugins() {
        List<LoadedPlugin> list = new ArrayList<>(loaded.values());
        list.sort(Comparator.comparing(plugin -> plugin.getManifest().getId()));
        return List.copyOf(list);
    }

    /**
     * 汇总所有当前存活插件的工具清单；进程已经挂掉的插件直接跳过
     */
    public List<PluginToolSpec> listTools() {
        List<PluginToolSpec> all = new ArrayList<>();
        for (LoadedPlugin plugin : loaded.values()) {
            if (!plugin.isAlive()) continue;
            all.addAll(plugin.getTools());
        }
        return List.copyOf(all);
    }

    /**
     * 把 plugin.describe 返回的松散结构解析成强类型工具定义，缺名字或格式不对的条目直接跳过
     */
    @SuppressWarnings("unchecked")
    private List<PluginToolSpec> parseTools(String pluginId, Object result) {
        // 返回里没带 tools 数组时按“无工具”处理，不直接打断握手
        if (!(result instanceof Map<?, ?> map) || !(map.get("tools") instanceof List<?> rawTools)) {
            return List.of();
        }

        // 逐条清洗工具元信息：没写名字的忽略，parameters 不是 Map 时退化成空 Map
        List<PluginToolSpec> specs = new ArrayList<>();
        for (Object item : rawTools) {
            if (!(item instanceof Map<?, ?> raw)) continue;
            String name = raw.get("name") == null ? "" : String.valueOf(raw.get("name")).strip();
            if (name.isEmpty()) continue;
            String desc = raw.get("description") == null ? "" : String.valueOf(raw.get("description"));
            boolean readOnly = Boolean.TRUE.equals(raw.get("readOnly"));
            Map<String, Object> params = raw.get("parameters") instanceof Map<?, ?> p
                    ? convertObjectMap((Map<Object, Object>) p)
                    : Map.of();
            specs.add(new PluginToolSpec(pluginId, name, desc, params, readOnly));
        }
        return specs;
    }

    /**
     * 把 Jackson 反序列化出来的 Map<?, ?> 键统一转成 String，并保持原字段顺序
     */
    private static Map<String, Object> convertObjectMap(Map<?, ?> source) {
        Map<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            copy.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        return copy;
    }

    /**
     * 关闭宿主时把所有已加载插件逐个卸载；先拷一份 id 列表避免边遍历边删除
     */
    @Override
    public void close() {
        for (String id : List.copyOf(loaded.keySet())) {
            unload(id);
        }
    }
}
