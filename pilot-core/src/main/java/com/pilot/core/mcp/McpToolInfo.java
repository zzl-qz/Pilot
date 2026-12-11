package com.pilot.core.mcp;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import tools.jackson.databind.JsonNode;

/**
 * 服务器声明的一个工具。{@code readOnlyHint} 来自 MCP 的 annotations，默认不可信：
 * 只有显式本地信任（用户批准并信任，或用户级覆盖策略）可以用于只读放行。
 *
 * <p>{@code annotations} 保留服务器原始声明，用于信任模型的工具哈希钉住：
 * 事后翻转 {@code readOnlyHint} 或改写 description/schema/{@code _meta.ui} 都会被哈希漂移发现。
 */
public record McpToolInfo(String name, String description, JsonNode inputSchema, boolean readOnlyHint,
    JsonNode annotations, UiMeta ui) {

    /** 工具可选的 MCP Apps 只读 UI 声明（解析自 {@code _meta.ui} 或 {@code _meta["ui/resourceUri"]}）。 */
    public record UiMeta(String resourceUri, String title, Integer height, List<String> permissions) {
        private static final int MAX_HEIGHT = 4096;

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

        /** 从工具 JSON 的 {@code _meta} 节点解析可选 UI 描述；缺少有效 {@code resourceUri} 时返回 {@code null}。 */
        public static UiMeta fromToolMeta(JsonNode meta) {
            if (meta == null || !meta.isObject()) {
                return null;
            }
            JsonNode uiNode = meta.path("ui");
            String uri = uiNode.isObject() ? uiNode.path("resourceUri").asString("").strip() : "";
            if (uri.isEmpty()) {
                uri = meta.path("ui/resourceUri").asString("").strip();
            }
            if (uri.isEmpty()) {
                return null;
            }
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

        private static List<String> parsePermissions(JsonNode node) {
            if (node == null || node.isMissingNode() || node.isNull()) {
                return List.of();
            }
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

    /** 兼容既有 5 参构造器（无 {@code _meta.ui} 时 {@code ui} 为 {@code null}）。 */
    public McpToolInfo(String name, String description, JsonNode inputSchema, boolean readOnlyHint,
        JsonNode annotations) {
        this(name, description, inputSchema, readOnlyHint, annotations, null);
    }
}
