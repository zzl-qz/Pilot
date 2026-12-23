package com.pilot.kit.provider.model;

import lombok.Getter;
import lombok.Setter;

import java.util.Map;

/**
 * 模型工具定义载体
 */
@Getter
@Setter
public class WireTool {

    private String name; // 工具协议名
    private String description; // 工具说明
    private Map<String, Object> parameters; // 入参 JSON Schema

    public WireTool() {
    }

    public WireTool(String name, String description, Map<String, Object> parameters) {
        this.name = name;
        this.description = description;
        this.parameters = parameters;
    }
}
