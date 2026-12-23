package com.pilot.core.tool;

import java.util.List;
import java.util.Map;

/**
 * 常用工具参数 JSON Schema 构造助手（枚举、取值范围、数组元素等特殊结构直接使用 Map.of）
 */
public final class ToolSchemas {

    private ToolSchemas() {
    }

    public static Map<String, Object> string(String description) {
        return Map.of("type", "string", "description", description);
    }

    public static Map<String, Object> integer(String description) {
        return Map.of("type", "integer", "description", description);
    }

    public static Map<String, Object> bool(String description) {
        return Map.of("type", "boolean", "description", description);
    }

    /**
     * 构造严格对象 Schema：声明字段与必填列表，拒绝未定义字段
     */
    public static Map<String, Object> object(Map<String, ?> properties, List<String> required) {
        return Map.of(
                "type", "object",
                "properties", properties,
                "required", required,
                "additionalProperties", false);
    }
}
