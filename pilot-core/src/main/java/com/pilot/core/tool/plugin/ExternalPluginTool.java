package com.pilot.core.tool.plugin;

import com.pilot.core.contract.Contracts;
import com.pilot.core.tool.Tool;
import com.pilot.kit.ext.PluginHost;
import com.pilot.kit.ext.PluginToolSpec;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 将 {@link PluginHost} 托管的跨进程插件工具桥接为 {@link Tool}，纳入核心工具注册表与权限门禁
 */
public class ExternalPluginTool implements Tool {

    private final PluginHost host; // 跨进程插件宿主
    private final PluginToolSpec spec; // 插件声明的工具规格

    public ExternalPluginTool(PluginHost host, PluginToolSpec spec) {
        this.host = Checks.isNotNull(host, "host 不能为空");
        this.spec = Checks.isNotNull(spec, "spec 不能为空");
    }

    /**
     * 构造与核心 {@link Contracts} 版本校验绑定的默认跨进程插件宿主
     */
    public static PluginHost createHost(ObjectMapper mapper, Set<String> allowedPermissions) {
        return createHost(mapper, allowedPermissions, null);
    }

    /**
     * 构造与核心 {@link Contracts} 版本校验及环境变量筛选器绑定的跨进程插件宿主
     */
    public static PluginHost createHost(ObjectMapper mapper, Set<String> allowedPermissions,
                                        Supplier<Map<String, String>> hostEnvSupplier) {
        PluginHost.HostEnvProvider envProvider = hostEnvSupplier == null ? null : hostEnvSupplier::get;
        return new PluginHost(mapper, reqs -> {
            Contracts.Check check = Contracts.check(reqs);
            return check.satisfied() ? null : check.describe();
        }, allowedPermissions, envProvider);
    }

    /**
     * 将宿主内所有当前存活的插件工具导出为 {@link Tool} 列表
     */
    public static List<Tool> toolsOf(PluginHost host) {
        Checks.isNotNull(host, "host 不能为空");
        return host.listTools().stream()
                .<Tool>map(spec -> new ExternalPluginTool(host, spec))
                .toList();
    }

    /**
     * 按指定插件 ID 白名单导出存活的插件工具，防止多工作区插件跨仓串台
     */
    public static List<Tool> toolsOf(PluginHost host, Set<String> allowedPluginIds) {
        if (allowedPluginIds == null || allowedPluginIds.isEmpty()) {
            return List.of();
        }
        Checks.isNotNull(host, "host 不能为空");
        return host.listTools().stream()
                .filter(spec -> allowedPluginIds.contains(spec.getPluginId()))
                .<Tool>map(spec -> new ExternalPluginTool(host, spec))
                .toList();
    }

    @Override
    public String name() {
        return "ext_" + spec.getPluginId().replace('-', '_') + "_" + spec.getName();
    }

    @Override
    public String description() {
        return spec.getDescription().isBlank()
                ? "外部插件工具 " + spec.getPluginId() + "/" + spec.getName()
                : spec.getDescription();
    }

    @Override
    public Map<String, Object> parameters() {
        return spec.getParameters();
    }

    @Override
    public boolean readOnly() {
        return spec.isReadOnly();
    }

    @Override
    public String execute(Map<String, Object> args) {
        try {
            return host.callTool(spec.getPluginId(), spec.getName(), args);
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
    }
}
