package com.pilot.core.mcp;

import com.pilot.kit.util.Checks;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * MCP 信任协调与只读 UI 校验工具：负责信任四态计算、S1->S2 工具钉住、定义漂移记录与只读授权复核
 */
final class McpTrustCoordinator {

    private McpTrustCoordinator() {
    }

    /**
     * 计算服务器信任四态：UNTRUSTED / TRUSTED_UNPINNED / TRUSTED / STALE
     */
    static String trustState(McpManager manager, McpTrustStore trustStore, Path workspace, String server) {
        // 无信任存储、没记录或当前配置不可用时统一判为 UNTRUSTED
        if (trustStore == null) {
            return "UNTRUSTED";
        }
        McpTrustStore.ServerTrust record = trustStore.record(workspace, server).orElse(null);
        if (record == null) {
            return "UNTRUSTED";
        }
        McpServerConfig config = manager.servers(workspace).get(server);
        if (config == null || !config.usable()) {
            return "UNTRUSTED";
        }

        // 配置哈希变了就是 STALE；一致时再按是否已钉住工具区分 TRUSTED_UNPINNED（S1）与 TRUSTED（S2）
        return record.configHash().equals(McpTrustStore.hash(config))
                ? (record.tools().isEmpty() ? "TRUSTED_UNPINNED" : "TRUSTED") : "STALE";
    }

    /**
     * 服务器运行中且已信任未钉住（S1）时，立即把当前观测的工具清单钉进信任记录（S1 -> S2）
     */
    static boolean pinIfRunning(McpManager manager, McpTrustStore trustStore, Path workspace, String server) {
        if (trustStore == null) {
            return false;
        }
        McpManager.Selection selected = manager.selection(workspace, server);
        McpServerConfig config = selected.config();
        if (config == null || !config.usable()) {
            return false;
        }

        // 先核对已有信任记录且配置哈希没漂移；若早就钉住过直接返回 true
        McpTrustStore.ServerTrust record = trustStore.record(workspace, server).orElse(null);
        if (record == null) {
            return false;
        }
        String currentHash = McpTrustStore.hash(config);
        if (!record.configHash().equals(currentHash)) {
            return false;
        }
        if (!record.tools().isEmpty()) {
            return true;
        }

        // 仅当客户端正在运行且手里已有观测到的工具清单时才落盘钉住
        if (!McpManager.isCurrent(selected) || !selected.client().running()) {
            return false;
        }
        List<McpToolInfo> observed = selected.client().cachedTools();
        if (observed.isEmpty()) {
            return false;
        }
        trustStore.pinTools(workspace, server, currentHash, pins(observed));
        return trustStore.record(workspace, server).map(saved -> !saved.tools().isEmpty()).orElse(false);
    }

    /**
     * 启动成功后的信任维护：S1 钉住本次声明，S2 比对已钉住工具并记录漂移说明而不静默覆盖记录
     */
    static void noteTrust(McpTrustStore trustStore, Map<String, String> notes, String clientKey, Path workspace,
            String server, McpServerConfig config, List<McpToolInfo> declared) {
        notes.remove(clientKey);
        if (trustStore == null || !config.usable()) {
            return;
        }
        McpTrustStore.ServerTrust record = trustStore.record(workspace, server).orElse(null);
        if (record == null || !record.configHash().equals(McpTrustStore.hash(config))) {
            return;
        }

        // 首次信任尚未钉住（S1）：直接拿本次声明建立工具基线
        if (record.tools().isEmpty()) {
            trustStore.pinTools(workspace, server, record.configHash(), pins(declared));
            return;
        }

        // 已钉住（S2）：逐个比对哈希，发现服务端偷偷改了工具定义就写进 notes 提醒重审
        List<String> drifted = new ArrayList<>();
        for (Map.Entry<String, McpTrustStore.ToolPin> pinned : record.tools().entrySet()) {
            McpToolInfo current = findToolByName(declared, pinned.getKey());
            if (current != null && !McpTrustStore.hash(current).equals(pinned.getValue().hash())) {
                drifted.add(pinned.getKey());
            }
        }
        if (!drifted.isEmpty()) {
            notes.put(clientKey, "工具定义与受信任版本不一致：" + String.join("、", drifted));
        }
    }

    // 在本次声明列表里按名称查找工具元数据
    private static McpToolInfo findToolByName(List<McpToolInfo> declared, String name) {
        for (McpToolInfo info : declared) {
            if (info.name().equals(name)) return info;
        }
        return null;
    }

    /**
     * 过滤出受信任服务器上声明了 {@code _meta.ui} 且通过 SHA-256 钉住校验的工具清单
     */
    static List<McpToolInfo> trustedUiTools(McpManager manager, McpClient client, Path workspace, String server) {
        List<McpToolInfo> observed = client.tools(McpManager.LIST_TIMEOUT);
        manager.pinIfRunning(workspace, server);
        List<McpToolInfo> result = new ArrayList<>();
        for (McpToolInfo info : observed) {
            if (info.ui() != null && McpTrustPolicy.appToolTrusted(manager, workspace, server, info)) {
                result.add(info);
            }
        }
        return List.copyOf(result);
    }

    /**
     * 校验只读 UI 资源 URI 与受信任工具钉住状态后读取 MCP App 资源
     */
    static McpAppResource readAppResource(McpManager manager, McpClient client, Path workspace, String server,
            String uri) {
        // 先确保已拉取并钉住工具，再把工具声明的 UI URI 拆成「可信白名单」和「已漂移黑名单」
        List<McpToolInfo> observed = client.tools(McpManager.LIST_TIMEOUT);
        manager.pinIfRunning(workspace, server);
        Set<String> declaredUris = new LinkedHashSet<>();
        Set<String> driftedUris = new LinkedHashSet<>();
        for (McpToolInfo info : observed) {
            if (info.ui() == null || info.ui().resourceUri().isBlank()) {
                continue;
            }
            if (McpTrustPolicy.appToolTrusted(manager, workspace, server, info)) {
                declaredUris.add(info.ui().resourceUri());
            } else {
                driftedUris.add(info.ui().resourceUri());
            }
        }

        // 校验协议合法且没被工具定义漂移拉黑后，才真正发起 resources/read
        String validated = McpAppResource.validateUri(uri, declaredUris);
        Checks.isTrue(!driftedUris.contains(validated),
                () -> new McpException("MCP 工具定义与受信任的 SHA-256 哈希不一致，已阻止读取关联 UI 资源"));
        return client.readAppResource(validated, declaredUris, McpManager.LIST_TIMEOUT);
    }

    /**
     * 调用前复核静态只读授权凭证是否仍然有效（崩溃自动重连后允许在策略与工具哈希不变时继续放行）
     */
    static boolean grantMatchesAfterCallStart(McpManager manager, Path workspace, String server, String tool,
            McpManager.ReadOnlyGrant grant, McpClient client, boolean crashedBefore) {
        if (grant == null) {
            return true;
        }
        McpManager.ReadOnlyGrant currentGrant = manager.readOnlyGrant(workspace, server, tool);
        if (currentGrant == null || currentGrant.client() != client) {
            return false;
        }
        if (grant.equals(currentGrant)) {
            return true;
        }
        return crashedBefore && Objects.equals(grant.policy(), currentGrant.policy())
                && Objects.equals(toolHash(grant.tools(), tool), toolHash(currentGrant.tools(), tool));
    }

    // 为首次观测到的工具列表生成默认未「始终允许」的钉住映射
    private static Map<String, McpTrustStore.ToolPin> pins(List<McpToolInfo> tools) {
        Map<String, McpTrustStore.ToolPin> pins = new LinkedHashMap<>();
        for (McpToolInfo info : tools) {
            pins.put(info.name(), new McpTrustStore.ToolPin(McpTrustStore.hash(info), false));
        }
        return pins;
    }

    // 计算工具列表里指定工具名的 SHA-256 定义指纹，找不到返回 null
    private static String toolHash(List<McpToolInfo> tools, String tool) {
        return tools.stream().filter(info -> info.name().equals(tool)).findFirst().map(McpTrustStore::hash)
                .orElse(null);
    }
}
