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

        // 锁内只允许 S1（tools 为空）且配置哈希匹配时写入基线，落盘失败按未钉住降级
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

        // 先把删除后的快照原子写盘，落盘成功再更新内存表，防磁盘和内存状态分叉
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
        // 远程 HTTP：按固定字段顺序和键字典序拼接 transport/url/headers 再算 SHA-256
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

        // 本地 stdio：按固定顺序拼接 command、保序 args 与键排序后的 env，避免 Map 迭代顺序影响指纹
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

    // 把工具可选的 _meta.ui 规范拼接进工具指纹，防止只改 UI 地址绕过钉住检查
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

    // 先落盘再改内存：落盘抛错时内存里保持原状，绝不出现内存说已信任但重启后丢失
    private void commit(String ws, String server, ServerTrust updated) {
        Map<String, ServerTrust> current = servers.getOrDefault(ws, Map.of());
        Map<String, ServerTrust> next = new LinkedHashMap<>(current);
        next.put(server, updated);
        save(snapshotWith(ws, next));
        servers.put(ws, Map.copyOf(next));
    }

    // 拷贝一份替换掉单个工作区条目的全量不可变快照，供原子写盘使用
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

    // 将全量信任快照序列化成带版本号的 JSON 并原子写回磁盘
    private void save(Map<String, Map<String, ServerTrust>> snapshot) {
        if (file == null) {
            return;
        }

        // 把两层 Map 组装成 {version, servers} 结构，原子落盘防写一半断电损坏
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

    // 把单台服务器的信任记录转成可序列化 JSON Map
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

    // 启动时从磁盘加载信任记录；文件超限、损坏或版本不对一律打告警并按全部未信任降级
    private void load() {
        if (file == null || !Files.isRegularFile(file)) {
            return;
        }

        // 先校验文件体积（<= 1 MiB）再解析 JSON，防异常大文件拖慢启动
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

        // 核对结构版本号后再逐个工作区还原内存索引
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

    // 解析单个工作区节点下的全部服务器信任条目
    private static Map<String, ServerTrust> parseWorkspaceServers(JsonNode wsNode) {
        Map<String, ServerTrust> byServer = new LinkedHashMap<>();
        for (String name : wsNode.propertyNames()) {
            byServer.put(name, trustJson(wsNode.path(name)));
        }
        return Map.copyOf(byServer);
    }

    // 把单台服务器的 JSON 节点还原成 ServerTrust，时间戳格式损坏时兜底回 Instant.EPOCH
    private static ServerTrust trustJson(JsonNode node) {
        Map<String, ToolPin> tools = new LinkedHashMap<>();
        JsonNode toolsNode = node.path("tools");
        for (String tool : toolsNode.propertyNames()) {
            JsonNode pin = toolsNode.path(tool);
            tools.put(tool, new ToolPin(pin.path("hash").asString(""), pin.path("allowed").asBoolean(false)));
        }

        // 兼容坏掉的 trustedAt 字符串，不让单个字段导致整条信任记录崩溃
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

    // 规范化 JSON 值：对象按 key 排序，数组保序，missing/null 统一为 null，确保语义等价的 JSON 算同哈希
    private static void canonical(JsonNode node, StringBuilder out) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            out.append("null");
            return;
        }

        // 对象按键名排序输出，消除服务端字段顺序波动带来的误报漂移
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

        // 数组按原顺序递归输出，标量直接用 JSON 文本表示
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

    // 按 JSON 字符串规则转义引号、反斜杠与控制字符，避免换行等字符污染规范文本边界
    private static void appendEscapedChar(char c, StringBuilder out) {
        // 常见空白和引号走短转义，其余不可见控制字符统一转 \\uXXXX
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
