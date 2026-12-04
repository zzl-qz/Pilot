package com.pilot.kit.ext;

import java.util.List;
import java.util.Map;

/**
 * 插件在 {@code plugin.describe} 握手中声明的工具描述（P6）。
 */
public record PluginToolSpec(String pluginId, String name, String description, Map<String, Object> parameters,
    boolean readOnly) {
    public PluginToolSpec {
        pluginId = pluginId == null ? "" : pluginId.strip();
        name = name == null ? "" : name.strip();
        description = description == null ? "" : description.strip();
        parameters = parameters == null || parameters.isEmpty()
            ? Map.of("type", "object", "properties", Map.of(), "required", List.of()) : Map.copyOf(parameters);
    }
}
