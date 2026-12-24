package com.pilot.core.mcp;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.Set;

/**
 * 仅来自用户级配置且绑定相同启动配置的本地权限策略；服务器注解和工作区配置不能自授信任
 */
@Getter
@EqualsAndHashCode
class McpPermissionPolicy {

    static final McpPermissionPolicy UNTRUSTED = new McpPermissionPolicy(false, Set.of(), Set.of()); // 默认不可信策略

    private final boolean trustReadOnlyHints; // 是否信任服务器自报的 readOnlyHint
    private final Set<String> readOnlyTools; // 本地声明为只读的工具名集合
    private final Set<String> requireApprovalTools; // 本地强制要求明确审批的工具名集合

    McpPermissionPolicy(boolean trustReadOnlyHints, Set<String> readOnlyTools, Set<String> requireApprovalTools) {
        this.trustReadOnlyHints = trustReadOnlyHints;
        this.readOnlyTools = Set.copyOf(readOnlyTools);
        this.requireApprovalTools = Set.copyOf(requireApprovalTools);
    }

    // 从用户级 pilotPermissions JSON 节点解析静态权限策略
    static McpPermissionPolicy from(JsonNode node) {
        return new McpPermissionPolicy(
                node.path("trustReadOnlyHints").isBoolean() && node.path("trustReadOnlyHints").asBoolean(false),
                names(node.path("readOnlyTools")), names(node.path("requireApprovalTools")));
    }

    // 显式要求审批的工具一票否决；否则在本地只读名单或信任 readOnlyHint 时免审批
    boolean readOnly(McpToolInfo info) {
        return !requireApprovalTools.contains(info.name())
                && (readOnlyTools.contains(info.name()) || trustReadOnlyHints && info.readOnlyHint());
    }

    // 从字符串数组里收集非空工具名
    private static Set<String> names(JsonNode node) {
        if (!node.isArray()) return Set.of();
        Set<String> values = new HashSet<>();
        for (JsonNode item : node) {
            if (item.isString() && !item.asString().isBlank()) values.add(item.asString());
        }
        return values;
    }
}
