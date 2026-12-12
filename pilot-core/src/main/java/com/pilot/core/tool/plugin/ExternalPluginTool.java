package com.pilot.core.tool.plugin;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import com.pilot.core.contract.Contracts;
import com.pilot.core.tool.Tool;
import com.pilot.kit.ext.PluginHost;
import com.pilot.kit.ext.PluginToolSpec;

import tools.jackson.databind.ObjectMapper;

/**
 * 将 {@link PluginHost} 托管的跨进程插件工具桥接为 {@link Tool}，纳入核心工具注册表与权限门禁（P6）。
 */
public final class ExternalPluginTool implements Tool {
    private final PluginHost host;
    private final PluginToolSpec spec;

    public ExternalPluginTool(PluginHost host, PluginToolSpec spec) {
        this.host = Objects.requireNonNull(host, "host must not be null");
        this.spec = Objects.requireNonNull(spec, "spec must not be null");
    }

    /** 构造与核心 {@link Contracts} 版本校验绑定的默认跨进程插件宿主。 */
    public static PluginHost createHost(ObjectMapper mapper, Set<String> allowedPermissions) {
        return createHost(mapper, allowedPermissions, null);
    }

    /** 构造与核心 {@link Contracts} 版本校验及环境变量筛选器绑定的跨进程插件宿主。 */
    public static PluginHost createHost(ObjectMapper mapper, Set<String> allowedPermissions,
        Supplier<Map<String, String>> hostEnvSupplier) {
        return new PluginHost(mapper, reqs -> {
            Contracts.Check check = Contracts.check(reqs);
            return check.satisfied() ? null : check.describe();
        }, allowedPermissions, hostEnvSupplier);
    }

    /** 将宿主内所有当前存活的插件工具导出为 {@link Tool} 列表。 */
    public static List<Tool> toolsOf(PluginHost host) {
        return host.listTools().stream().<Tool>map(spec -> new ExternalPluginTool(host, spec)).toList();
    }

    /** 按指定插件 ID 白名单导出存活的插件工具，防止多工作区插件跨仓串台。 */
    public static List<Tool> toolsOf(PluginHost host, Set<String> allowedPluginIds) {
        if (allowedPluginIds == null || allowedPluginIds.isEmpty()) {
            return List.of();
        }
        return host.listTools().stream().filter(spec -> allowedPluginIds.contains(spec.pluginId()))
            .<Tool>map(spec -> new ExternalPluginTool(host, spec)).toList();
    }

    @Override
    public String name() {
        return "ext_" + spec.pluginId().replace('-', '_') + "_" + spec.name();
    }

    @Override
    public String description() {
        return spec.description().isBlank() ? "外部插件工具 " + spec.pluginId() + "/" + spec.name() : spec.description();
    }

    @Override
    public Map<String, Object> parameters() {
        return spec.parameters();
    }

    @Override
    public boolean readOnly() {
        return spec.readOnly();
    }

    @Override
    public String execute(Map<String, Object> args) {
        try {
            return host.callTool(spec.pluginId(), spec.name(), args);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
    }
}
