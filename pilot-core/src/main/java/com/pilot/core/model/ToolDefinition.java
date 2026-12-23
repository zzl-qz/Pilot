package com.pilot.core.model;

import java.util.Map;

/**
 * 下发给模型的函数工具定义（名称、说明与 JSON Schema 参数）
 */
public record ToolDefinition(String name, String description, Map<String, Object> parameters) {
}
