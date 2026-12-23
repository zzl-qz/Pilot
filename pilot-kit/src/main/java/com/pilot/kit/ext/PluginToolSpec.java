package com.pilot.kit.ext;

import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.Setter;

import java.util.List;
import java.util.Map;

/**
 * 插件在 plugin.describe 握手中声明的工具描述模型
 */
@Getter
@Setter
public class PluginToolSpec {

    private static final Map<String, Object> DEFAULT_EMPTY_SCHEMA =
            Map.of("type", "object", "properties", Map.of(), "required", List.of());

    private String pluginId = ""; // 所属插件标识
    private String name = ""; // 工具原名
    private String description = ""; // 工具说明
    private Map<String, Object> parameters = DEFAULT_EMPTY_SCHEMA; // 工具入参 JSON Schema
    private boolean readOnly; // 是否只读工具

    public PluginToolSpec() {
    }

    public PluginToolSpec(String pluginId, String name, String description, Map<String, Object> parameters,
                          boolean readOnly) {
        this.pluginId = Copies.trimmed(pluginId);
        this.name = Copies.trimmed(name);
        this.description = Copies.trimmed(description);
        this.parameters = (parameters == null || parameters.isEmpty())
                ? DEFAULT_EMPTY_SCHEMA
                : Map.copyOf(parameters);
        this.readOnly = readOnly;
    }
}
