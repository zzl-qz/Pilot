package com.pilot.core.mcp;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 服务器声明的单个 MCP 工具元数据
 * <p>
 * {@code readOnlyHint} 由服务器自报且默认不可信，需结合本地信任钉住使用；
 * {@code annotations} 与可选 {@code ui} 元数据一并参与工具 SHA-256 指纹计算以防止漂移篡改。
 */
public record McpToolInfo(String name, String description, JsonNode inputSchema, boolean readOnlyHint,
        JsonNode annotations, UiMeta ui) {

    /**
     * 工具可选的 MCP Apps 只读 UI 声明（解析自 {@code _meta.ui} 或 {@code _meta["ui/resourceUri"]}）
     */
    public record UiMeta(String resourceUri, String title, Integer height, List<String> permissions) {

        private static final int MAX_HEIGHT = 4096; // UI 面板允许声明的最大高度像素

        public UiMeta {
            resourceUri = resourceUri == null ? "" : resourceUri.strip();
            title = title == null ? "" : title.strip();
            if (height != null && height <= 0) {
                height = null;
            } else if (height != null && height > MAX_HEIGHT) {
                height = MAX_HEIGHT;
            }
            permissions = permissions == null ? List.of() : List.copyOf(permissions);
        }

        /**
         * 从工具 JSON 的 {@code _meta} 节点解析可选 UI 元数据；缺少有效 {@code resourceUri} 时返回 {@code null}
         */
        public static UiMeta fromToolMeta(JsonNode meta) {
            if (meta == null || !meta.isObject()) {
                return null;
            }

            // 兼容两种 MCP Apps 协议写法：_meta.ui.resourceUri 与扁平的 _meta["ui/resourceUri"]
            JsonNode uiNode = meta.path("ui");
            String uri = uiNode.isObject() ? uiNode.path("resourceUri").asString("").strip() : "";
            if (uri.isEmpty()) {
                uri = meta.path("ui/resourceUri").asString("").strip();
            }
            if (uri.isEmpty()) {
                return null;
            }

            // 提取标题、封顶高度（<= 4096px）和声明权限列表
            String title = uiNode.isObject() ? uiNode.path("title").asString("").strip() : "";
            Integer height = null;
            if (uiNode.isObject() && uiNode.path("height").isNumber()) {
                int raw = uiNode.path("height").asInt(0);
                if (raw > 0) {
                    height = Math.min(raw, MAX_HEIGHT);
                }
            }
            List<String> permissions = parsePermissions(uiNode.isObject() ? uiNode.path("permissions") : null);
            return new UiMeta(uri, title, height, permissions);
        }

        // 解析 UI 权限声明，兼容 ["clipboard"] 数组和 {"clipboard": true} 布尔对象两种格式
        private static List<String> parsePermissions(JsonNode node) {
            if (node == null || node.isMissingNode() || node.isNull()) {
                return List.of();
            }

            // 用 LinkedHashSet 去重并保序，数组取非空项、对象只收值为 true 的键
            Set<String> items = new LinkedHashSet<>();
            if (node.isArray()) {
                for (JsonNode item : node) {
                    if (item.isString()) {
                        String val = item.asString("").strip();
                        if (!val.isEmpty()) {
                            items.add(val);
                        }
                    }
                }
            } else if (node.isObject()) {
                for (String key : node.propertyNames()) {
                    if (node.path(key).asBoolean(false) && !key.isBlank()) {
                        items.add(key.strip());
                    }
                }
            }
            return items.isEmpty() ? List.of() : List.copyOf(new ArrayList<>(items));
        }
    }

    public McpToolInfo {
        description = description == null ? "" : description.strip();
    }

    /**
     * 兼容既有 5 参构造器（无 {@code _meta.ui} 时 {@code ui} 为 {@code null}）
     */
    public McpToolInfo(String name, String description, JsonNode inputSchema, boolean readOnlyHint,
            JsonNode annotations) {
        this(name, description, inputSchema, readOnlyHint, annotations, null);
    }
}
