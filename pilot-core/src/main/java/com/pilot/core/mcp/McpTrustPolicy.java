package com.pilot.core.mcp;

import java.nio.file.Path;
import java.util.Optional;

/**
 * MCP 权限决策矩阵：信任是服务器的属性，而非工具的自我声明
 * <p>
 * 仅在「用户已显式信任该服务器 + 配置哈希未变 + 工具哈希已钉住且匹配」时才允许 {@code readOnlyHint} 参与免审批；
 * 参数不全、未配置或配置不可用等报错路径统一放行，因为执行只会返回错误且无副作用。
 */
final class McpTrustPolicy {

    private McpTrustPolicy() {
    }

    /**
     * 查询类操作是否免审批：列出配置、查询已运行或已信任服务器放行，启动未信任服务器需审批
     */
    static boolean listingReadOnly(McpManager manager, Path workspace, String server) {
        if (server == null) {
            return true;
        }
        return listingReadOnly(manager, workspace, server, manager.selection(workspace, server));
    }

    static boolean listingReadOnly(McpManager manager, Path workspace, String server, McpManager.Selection selected) {
        if (server == null) {
            return true;
        }
        McpServerConfig config = selected.config();
        if (config == null || !config.usable()) {
            return true;
        }
        return manager.availableForInvocation(workspace, server) || trusted(manager, workspace, server);
    }

    /**
     * 启动未信任服务器等同执行配置命令，即便在 AUTO 权限档位也必须先经用户批准
     */
    static boolean listingNeedsConfirm(McpManager manager, Path workspace, String server) {
        if (server == null) {
            return false;
        }
        McpServerConfig config = manager.servers(workspace).get(server);
        if (config == null || !config.usable()) {
            return false;
        }
        return !manager.availableForInvocation(workspace, server) && !trusted(manager, workspace, server);
    }

    /**
     * 调用是否免审批：静态本地策略（pilotPermissions）或动态信任钉住（readOnlyHint / 始终允许）命中其一且未被强制审批否决
     */
    static boolean callReadOnly(McpManager manager, Path workspace, String server, String tool) {
        if (server == null || tool == null) {
            return true;
        }
        McpServerConfig config = manager.servers(workspace).get(server);
        if (config == null || !config.usable()) {
            return true;
        }
        // 静态本地策略优先：强制审批名单直接否决，否则命中只读清单或信任自报标记即放行
        McpPermissionPolicy policy = manager.permissionPolicy(workspace, server);
        if (policy.getRequireApprovalTools().contains(tool)) {
            return false;
        }
        for (McpToolInfo info : manager.knownToolsForPolicy(workspace, server)) {
            if (info.name().equals(tool) && policy.readOnly(info)) {
                return true;
            }
        }
        // 动态信任：需配置哈希匹配、工具已钉住且当前定义哈希未漂移
        Optional<McpTrustStore.ServerTrust> record = pinnedRecord(manager, workspace, server);
        if (record.isEmpty()) {
            return false;
        }
        McpToolInfo observed = null;
        for (McpToolInfo info : manager.knownToolsForPolicy(workspace, server)) {
            if (info.name().equals(tool)) {
                observed = info;
                break;
            }
        }
        if (observed == null) {
            return false;
        }
        McpTrustStore.ToolPin pin = record.get().tools().get(tool);
        if (pin == null || !pin.hash().equals(McpTrustStore.hash(observed))) {
            return false;
        }
        return observed.readOnlyHint() || pin.allowed();
    }

    /**
     * 非只读且非报错路径的工具调用一律需要明确确认
     */
    static boolean callNeedsConfirm(McpManager manager, Path workspace, String server, String tool) {
        if (server == null || tool == null) {
            return false;
        }
        McpServerConfig config = manager.servers(workspace).get(server);
        if (config == null || !config.usable()) {
            return false;
        }
        return !callReadOnly(manager, workspace, server, tool);
    }

    /**
     * 服务器是否存在生效的信任记录（S1 或 S2）：配置可用且配置哈希一致
     */
    static boolean trusted(McpManager manager, Path workspace, String server) {
        McpTrustStore store = manager.trustStore();
        if (store == null) {
            return false;
        }
        Optional<McpTrustStore.ServerTrust> record = store.record(workspace, server);
        if (record.isEmpty()) {
            return false;
        }
        McpServerConfig config = manager.servers(workspace).get(server);
        return config != null && config.usable() && record.get().configHash().equals(McpTrustStore.hash(config));
    }

    /**
     * 校验 MCP App UI 工具是否通过信任与 SHA-256 钉住检查
     */
    static boolean appToolTrusted(McpManager manager, Path workspace, String server, McpToolInfo tool) {
        if (tool == null || !trusted(manager, workspace, server)) {
            return false;
        }
        Optional<McpTrustStore.ServerTrust> record = manager.trustStore().record(workspace, server);
        if (record.isEmpty()) {
            return false;
        }

        // S1 尚未钉住前先按服务器级信任放行；一旦进入 S2 就严格比对工具 SHA-256 指纹
        var pins = record.get().tools();
        if (pins.isEmpty()) {
            return true;
        }
        McpTrustStore.ToolPin pin = pins.get(tool.name());
        return pin != null && pin.hash().equals(McpTrustStore.hash(tool));
    }

    // 仅在服务器已进入 S2（有工具钉住记录）且当前配置哈希匹配时返回信任记录
    private static Optional<McpTrustStore.ServerTrust> pinnedRecord(McpManager manager, Path workspace, String server) {
        McpTrustStore store = manager.trustStore();
        if (store == null) {
            return Optional.empty();
        }
        Optional<McpTrustStore.ServerTrust> record = store.record(workspace, server);
        if (record.isEmpty() || record.get().tools().isEmpty()) {
            return Optional.empty();
        }
        McpServerConfig config = manager.servers(workspace).get(server);
        return config != null && config.usable() && record.get().configHash().equals(McpTrustStore.hash(config))
                ? record : Optional.empty();
    }
}
