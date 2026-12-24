package com.pilot.kit.ext;

import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.Setter;

import java.util.List;
import java.util.Map;

/**
 * 插件在 plugin.describe 握手时上报的单个工具定义（包含工具名、说明、入参 Schema 和是否只读）
 */
@Getter
@Setter
public class PluginToolSpec {

    // 插件没声明参数 Schema 时兜底用的空对象结构，避免下游注册模型工具时报错
    private static final Map<String, Object> DEFAULT_EMPTY_SCHEMA =
            Map.of("type", "object", "properties", Map.of(), "required", List.of());

    private String pluginId = ""; // 所属插件标识
    private String name = ""; // 工具原名
    private String description = ""; // 工具说明
    private Map<String, Object> parameters = DEFAULT_EMPTY_SCHEMA; // 工具入参 JSON Schema
    private boolean readOnly; // 是否只读工具

    public PluginToolSpec() {
    }

    /**
     * 清洗并拷贝工具描述；入参 Schema 为空时自动补上默认空对象 Schema
     */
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
