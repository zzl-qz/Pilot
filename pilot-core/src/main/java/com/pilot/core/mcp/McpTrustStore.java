package com.pilot.core.mcp;

import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Copies;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户对 MCP 服务器的信任记录，按（工作区绝对路径, 服务器名）键
 * <p>
 * {@code configHash} 钉住用户批准的启动命令或远程端点，{@code toolHash} 钉住服务器声明的每个工具定义；
 * 记录缺失、损坏或版本不识别时降级为全部未信任，变更操作遵循锁内「先落盘再提交内存」。
 */
@Slf4j
public class McpTrustStore {

    static final int FORMAT_VERSION = 1; // 信任文件结构版本号

    /**
     * 单个工具的钉住状态；{@code allowed=true} 表示用户对其做过「始终允许」
     */
    public record ToolPin(String hash, boolean allowed) {
    }

    /**
     * 单个服务器的信任状态：{@code tools} 为空表示已批准配置但尚未钉住工具清单（S1）
     */
    public record ServerTrust(String configHash, Instant trustedAt, Map<String, ToolPin> tools) {
        public ServerTrust {
            tools = Copies.map(tools);
        }
    }

    private final ObjectMapper mapper; // JSON 序列化器
    private final Path file; // 持久化文件路径，null 表示纯内存模式
    private final Map<String, Map<String, ServerTrust>> servers = new ConcurrentHashMap<>(); // 工作区 -> 服务器 -> 信任记录

    public McpTrustStore(ObjectMapper mapper, Path file) {
        this.mapper = mapper;
        this.file = file;
        load();
    }

    public Optional<ServerTrust> record(Path workspace, String server) {
        Map<String, ServerTrust> byServer = servers.get(workspaceKey(workspace));
        return byServer == null ? Optional.empty() : Optional.ofNullable(byServer.get(server));
    }

    /**
     * 记录用户对服务器当前启动配置的信任；配置未变时保留已钉住工具，变化时清空待重新钉住
     */
    public synchronized void trust(Path workspace, String server, String configHash) {
        String ws = workspaceKey(workspace);
        ServerTrust existing = servers.getOrDefault(ws, Map.of()).get(server);
        Map<String, ToolPin> keep =
                existing != null && existing.configHash().equals(configHash) ? existing.tools() : Map.of();
        commit(ws, server, new ServerTrust(configHash, Instant.now(), keep));
    }

    /**
     * 将首次信任后观测到的工具清单钉进信任记录（S1 -> S2）；已钉住的记录绝不静默覆盖
     */
    public boolean pinTools(Path workspace, String server, String configHash, Map<String, ToolPin> tools) {
        if (tools == null || tools.isEmpty()) {
            return false;
        }
        String ws = workspaceKey(workspace);
        synchronized (this) {
            ServerTrust existing = servers.getOrDefault(ws, Map.of()).get(server);
            if (existing == null || !existing.configHash().equals(configHash) || !existing.tools().isEmpty()) {
                return false;
            }
            ServerTrust updated = new ServerTrust(existing.configHash(), existing.trustedAt(), tools);
            try {
                commit(ws, server, updated);
            } catch (RuntimeException e) {
                log.warn("MCP 工具钉住记录未能落盘（{}）：{}；本次按未钉住处理", ws, e.getMessage());
                return false;
            }
            return true;
        }
    }

    /**
     * 对单个工具记录「始终允许」并同步钉住当前观测哈希；服务器未信任时返回 {@code false}
     */
    public synchronized boolean allowTool(Path workspace, String server, String tool, String hash) {
        String ws = workspaceKey(workspace);
        ServerTrust existing = servers.getOrDefault(ws, Map.of()).get(server);
        if (existing == null) {
            return false;
        }
        Map<String, ToolPin> tools = new LinkedHashMap<>(existing.tools());
        tools.put(tool, new ToolPin(hash, true));
        commit(ws, server, new ServerTrust(existing.configHash(), existing.trustedAt(), tools));
        return true;
    }

    /**
     * 撤销服务器信任记录，后续一切操作回到逐次审批
     */
    public synchronized void revoke(Path workspace, String server) {
        String ws = workspaceKey(workspace);
        Map<String, ServerTrust> current = servers.get(ws);
        if (current == null || !current.containsKey(server)) {
            return;
        }
        Map<String, ServerTrust> updated = new LinkedHashMap<>(current);
        updated.remove(server);
        save(snapshotWith(ws, updated));
        if (updated.isEmpty()) {
            servers.remove(ws);
        } else {
            servers.put(ws, Map.copyOf(updated));
        }
    }

    /**
     * 服务器配置指纹：stdio 钉住 command+args+env（兼容 v1），远程钉住 transport+url+headers
     */
    public static String hash(McpServerConfig config) {
        if (config.isRemote()) {
            StringBuilder canonical = new StringBuilder("mcp-remote-config-v1\n");
            canonical.append("transport=").append(escape(String.valueOf(config.transport()))).append('\n');
            canonical.append("url=").append(escape(String.valueOf(config.url()))).append('\n');
            Map<String, String> headers = new TreeMap<>();
            if (config.headers() != null) {
                headers.putAll(config.headers());
            }
            canonical.append("headers=").append(headers.size()).append('\n');
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                canonical.append("header.").append(escape(entry.getKey())).append('=')
                        .append(escape(entry.getValue())).append('\n');
            }
            return sha256(canonical.toString());
        }
        StringBuilder canonical = new StringBuilder("mcp-config-v1\n");
        canonical.append("command=").append(escape(String.valueOf(config.command()))).append('\n');
        canonical.append("args=").append(config.args().size()).append('\n');
        for (String arg : config.args()) {
            canonical.append("arg=").append(escape(arg)).append('\n');
        }
        Map<String, String> env = new TreeMap<>();
        if (config.env() != null) {
            env.putAll(config.env());
        }
        canonical.append("env=").append(env.size()).append('\n');
        for (Map.Entry<String, String> entry : env.entrySet()) {
            canonical.append("env.").append(escape(entry.getKey())).append('=')
                    .append(escape(entry.getValue())).append('\n');
        }
        return sha256(canonical.toString());
    }

    /**
     * 工具声明指纹：name + description + inputSchema + annotations（及可选 {@code _meta.ui}）
     */
    public static String hash(McpToolInfo tool) {
        StringBuilder canonical = new StringBuilder("mcp-tool-v1\n");
        canonical.append("name=").append(escape(tool.name())).append('\n');
        canonical.append("description=").append(escape(tool.description())).append('\n');
        canonical.append("schema=");
        canonical(tool.inputSchema(), canonical);
        canonical.append("\nannotations=");
        canonical(tool.annotations(), canonical);
        appendUiMeta(tool.ui(), canonical);
        return sha256(canonical.toString());
    }

    private static void appendUiMeta(McpToolInfo.UiMeta ui, StringBuilder canonical) {
        if (ui == null) return;
        canonical.append("\nui={\"height\":").append(ui.height() == null ? "null" : ui.height());
        canonical.append(",\"permissions\":[");
        for (String perm : ui.permissions()) {
            canonical.append(escape(perm)).append(',');
        }
        canonical.append("],\"resourceUri\":").append(escape(ui.resourceUri()));
        canonical.append(",\"title\":").append(escape(ui.title())).append('}');
    }

    private void commit(String ws, String server, ServerTrust updated) {
        Map<String, ServerTrust> current = servers.getOrDefault(ws, Map.of());
        Map<String, ServerTrust> next = new LinkedHashMap<>(current);
        next.put(server, updated);
        save(snapshotWith(ws, next));
        servers.put(ws, Map.copyOf(next));
    }

    private Map<String, Map<String, ServerTrust>> snapshotWith(String ws, Map<String, ServerTrust> updated) {
        Map<String, Map<String, ServerTrust>> next = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, ServerTrust>> entry : servers.entrySet()) {
            if (!entry.getKey().equals(ws)) {
                next.put(entry.getKey(), Map.copyOf(entry.getValue()));
            }
        }
        if (updated != null && !updated.isEmpty()) {
            next.put(ws, Map.copyOf(updated));
        }
        return next;
    }

    private void save(Map<String, Map<String, ServerTrust>> snapshot) {
        if (file == null) {
            return;
        }
        Map<String, Object> serversJson = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, ServerTrust>> wsEntry : snapshot.entrySet()) {
            Map<String, Object> byServer = new LinkedHashMap<>();
            for (Map.Entry<String, ServerTrust> trust : wsEntry.getValue().entrySet()) {
                byServer.put(trust.getKey(), serverJson(trust.getValue()));
            }
            serversJson.put(wsEntry.getKey(), byServer);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", FORMAT_VERSION);
        root.put("servers", serversJson);
        try {
            FileTrees.writeAtomic(file, mapper.writeValueAsString(root));
        } catch (IOException e) {
            throw new IllegalStateException("无法写入 MCP 信任记录 " + file + ": " + e.getMessage(), e);
        }
    }

    private static Map<String, Object> serverJson(ServerTrust trust) {
        Map<String, Object> tools = new LinkedHashMap<>();
        for (Map.Entry<String, ToolPin> pin : trust.tools().entrySet()) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("hash", pin.getValue().hash());
            entry.put("allowed", pin.getValue().allowed());
            tools.put(pin.getKey(), entry);
        }
        Map<String, Object> server = new LinkedHashMap<>();
        server.put("configHash", trust.configHash());
        server.put("trustedAt", trust.trustedAt().toString());
        server.put("tools", tools);
        return server;
    }

    private void load() {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }
        try {
            if (Files.size(file) > McpJson.MAX_CONFIG_BYTES) {
                log.warn("MCP 信任记录 {} 超过大小上限，所有服务器按未信任处理", file);
                return;
            }
        } catch (IOException e) {
            log.warn("MCP 信任记录 {} 无法读取大小，按未信任处理: {}", file, e.getMessage());
            return;
        }
        JsonNode root;
        try {
            root = mapper.readTree(Files.readString(file));
        } catch (IOException | RuntimeException e) {
            log.warn("MCP 信任记录 {} 无法读取，所有服务器按未信任处理: {}", file, e.getMessage());
            return;
        }
        if (root.path("version").asInt(-1) != FORMAT_VERSION) {
            log.warn("MCP 信任记录 {} 版本不识别（期望 {}），所有服务器按未信任处理", file, FORMAT_VERSION);
            return;
        }
        try {
            JsonNode serversNode = root.path("servers");
            for (String ws : serversNode.propertyNames()) {
                servers.put(ws, parseWorkspaceServers(serversNode.path(ws)));
            }
        } catch (RuntimeException e) {
            log.warn("MCP 信任记录 {} 结构异常，忽略损坏内容: {}", file, e.getMessage());
        }
    }

    private static Map<String, ServerTrust> parseWorkspaceServers(JsonNode wsNode) {
        Map<String, ServerTrust> byServer = new LinkedHashMap<>();
        for (String name : wsNode.propertyNames()) {
            byServer.put(name, trustJson(wsNode.path(name)));
        }
        return Map.copyOf(byServer);
    }

    private static ServerTrust trustJson(JsonNode node) {
        Map<String, ToolPin> tools = new LinkedHashMap<>();
        JsonNode toolsNode = node.path("tools");
        for (String tool : toolsNode.propertyNames()) {
            JsonNode pin = toolsNode.path(tool);
            tools.put(tool, new ToolPin(pin.path("hash").asString(""), pin.path("allowed").asBoolean(false)));
        }
        Instant trustedAt;
        try {
            trustedAt = Instant.parse(node.path("trustedAt").asString(""));
        } catch (RuntimeException e) {
            trustedAt = Instant.EPOCH;
        }
        return new ServerTrust(node.path("configHash").asString(""), trustedAt, tools);
    }

    private static String workspaceKey(Path workspace) {
        return workspace.toAbsolutePath().normalize().toString();
    }

    // 规范化 JSON 值：对象按 key 排序，数组保序，missing/null 统一为 null
    private static void canonical(JsonNode node, StringBuilder out) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            out.append("null");
            return;
        }
        if (node.isObject()) {
            List<String> names = new ArrayList<>();
            node.propertyNames().forEach(names::add);
            Collections.sort(names);
            out.append('{');
            for (String name : names) {
                out.append(escape(name)).append(':');
                canonical(node.path(name), out);
                out.append(',');
            }
            out.append('}');
            return;
        }
        if (node.isArray()) {
            out.append('[');
            for (JsonNode item : node) {
                canonical(item, out);
                out.append(',');
            }
            out.append(']');
            return;
        }
        out.append(node.toString());
    }

    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2);
        appendEscaped(value, out);
        return out.toString();
    }

    private static void appendEscaped(String value, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            appendEscapedChar(value.charAt(i), out);
        }
        out.append('"');
    }

    private static void appendEscapedChar(char c, StringBuilder out) {
        switch (c) {
            case '"' -> out.append("\\\"");
            case '\\' -> out.append("\\\\");
            case '\n' -> out.append("\\n");
            case '\r' -> out.append("\\r");
            case '\t' -> out.append("\\t");
            default -> {
                if (c < 0x20) {
                    out.append(String.format("\\u%04x", (int) c));
                } else {
                    out.append(c);
                }
            }
        }
    }

    private static String sha256(String text) {
        return "sha256:" + Sha256.hex(text);
    }
}
