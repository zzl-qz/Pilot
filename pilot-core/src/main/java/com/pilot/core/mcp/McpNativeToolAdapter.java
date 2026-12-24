package com.pilot.core.mcp;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.util.Sha256;
import com.pilot.core.util.Texts;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 原生类型化 MCP 工具适配器：把已连接 MCP 服务器的单个工具物化为带精简 JSON Schema 的一等 {@link Tool}
 * <p>
 * 通过 {@code ToolRegistry.registerDeferred} 按需暴露，权限校验与结果定界完全复用 {@link McpCallTool}，
 * Schema 瘦身清洗委托给 {@link McpSchemaNormalizer}。
 */
public class McpNativeToolAdapter implements Tool {

    static final int MAX_SCHEMA_DESCRIPTION_CHARS = McpSchemaNormalizer.MAX_SCHEMA_DESCRIPTION_CHARS; // 字段描述字符上限
    static final int MAX_SCHEMA_BYTES = McpSchemaNormalizer.MAX_SCHEMA_BYTES; // Schema 字节上限

    private final McpManager manager; // MCP 管理器
    private final Path workspace; // 规范化工作区路径
    private final String server; // 目标服务器名
    private final McpToolInfo info; // 远程工具元数据
    private final McpCallTool delegate; // 复用权限与执行逻辑的底层调用工具
    private final String toolName; // 消歧后的原生工具名
    private volatile Map<String, Object> cachedParameters; // 缓存的归一化参数 Schema

    public McpNativeToolAdapter(McpManager manager, Path workspace, String server, McpToolInfo info) {
        this(manager, workspace, server, info,
                nativeName(Checks.isNotNull(server, "MCP 服务器名不能为空"),
                        Checks.isNotNull(info, "MCP 工具元数据不能为空").name()));
    }

    private McpNativeToolAdapter(McpManager manager, Path workspace, String server, McpToolInfo info, String toolName) {
        this.manager = Checks.isNotNull(manager, "MCP 管理器不能为空");
        this.workspace = Checks.isNotNull(workspace, "工作区路径不能为空").toAbsolutePath().normalize();
        this.server = Checks.isNotNull(server, "MCP 服务器名不能为空");
        this.info = Checks.isNotNull(info, "MCP 工具元数据不能为空");
        this.delegate = new McpCallTool(this.manager, this.workspace);
        this.toolName = Checks.isNotNull(toolName, "原生工具名不能为空");
    }

    // 生成合法的原生工具名 mcp__<server>__<tool>，超过 64 字符时截断并拼上 8 位短哈希防撞名
    public static String nativeName(String server, String tool) {
        String safeServer = server.replaceAll("[^A-Za-z0-9_-]", "_");
        String safeTool = tool.replaceAll("[^A-Za-z0-9_-]", "_");
        String combined = "mcp__" + safeServer + "__" + safeTool;
        if (combined.length() <= 64) {
            return combined;
        }
        String suffix = "_" + shortHash(server, tool);
        return combined.substring(0, 64 - suffix.length()) + suffix;
    }

    /**
     * 对重名（非法字符归一化或双下划线边界冲突）的原生适配器追加确定性短哈希后缀消歧
     */
    public static List<McpNativeToolAdapter> disambiguate(List<McpNativeToolAdapter> adapters) {
        if (adapters == null || adapters.size() <= 1) {
            return adapters == null ? List.of() : List.copyOf(adapters);
        }

        // 先统计每个归一化名称出现次数，不冲突的名字直接占坑，避免重命名后又撞上正常工具
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (McpNativeToolAdapter adapter : adapters) {
            counts.merge(adapter.name(), 1, Integer::sum);
        }
        Set<String> used = new HashSet<>();
        for (McpNativeToolAdapter adapter : adapters) {
            if (counts.getOrDefault(adapter.name(), 0) == 1) {
                used.add(adapter.name());
            }
        }

        // 只给发生重名的适配器换上带哈希后缀的新名字，保留原有顺序
        List<McpNativeToolAdapter> resolved = new ArrayList<>(adapters.size());
        for (McpNativeToolAdapter adapter : adapters) {
            if (counts.getOrDefault(adapter.name(), 0) == 1) {
                resolved.add(adapter);
                continue;
            }
            String unique = uniqueSuffixedName(adapter.server, adapter.info.name(), adapter.name(), used);
            used.add(unique);
            resolved.add(new McpNativeToolAdapter(adapter.manager, adapter.workspace, adapter.server,
                    adapter.info, unique));
        }
        return List.copyOf(resolved);
    }

    static Map<String, Object> normalizeSchema(JsonNode schema) {
        return McpSchemaNormalizer.normalize(schema);
    }

    @Override
    public String name() {
        return toolName;
    }

    @Override
    public String description() {
        String desc = info.description() == null || info.description().isBlank()
                ? "调用 MCP 服务器 " + server + " 的 " + info.name() + " 工具"
                : Texts.oneLine(info.description(), MAX_SCHEMA_DESCRIPTION_CHARS);
        return "[MCP " + server + "." + info.name() + "] " + desc;
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> cached = cachedParameters;
        if (cached != null) {
            return cached;
        }
        Map<String, Object> normalized = normalizeSchema(info.inputSchema());
        cachedParameters = normalized;
        return normalized;
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        return delegate.readOnly(wrapArgs(args));
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        return delegate.confirm(wrapArgs(args));
    }

    @Override
    public boolean approvalRequiredEvenInAuto(Map<String, Object> args) {
        return delegate.approvalRequiredEvenInAuto(wrapArgs(args));
    }

    @Override
    public String approvalDescription(Map<String, Object> args) {
        return delegate.approvalDescription(wrapArgs(args));
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        return delegate.approvalBinding(wrapArgs(args));
    }

    @Override
    public Availability availability() {
        return manager.availableForInvocation(workspace, server) ? Availability.ready()
                : Availability.unavailable("MCP 服务器 " + server + " 未运行");
    }

    @Override
    public String execute(Map<String, Object> args) {
        return executeResult(args).text();
    }

    @Override
    public ToolResult executeResult(Map<String, Object> args) {
        return delegate.executeResult(wrapArgs(args));
    }

    // 把模型直接传入的参数原样包装成 mcp_call 需要的 {server, tool, arguments} 结构
    private Map<String, Object> wrapArgs(Map<String, Object> args) {
        Map<String, Object> wrapped = new LinkedHashMap<>();
        wrapped.put("server", server);
        wrapped.put("tool", info.name());
        wrapped.put("arguments", args == null ? Map.of() : args);
        return wrapped;
    }

    // 逐步加长 SHA-256 哈希后缀直到不重名，极端撞车时再追加数字序号兜底
    private static String uniqueSuffixedName(String server, String tool, String baseName, Set<String> used) {
        String digest = Sha256.hex(server + "\u0000" + tool);

        // 先尝试 8、12、16... 位哈希后缀，保证同名集合里结果确定且尽量短
        for (int len = 8; len <= digest.length(); len += 4) {
            String candidate = appendHashSuffix(baseName, digest.substring(0, len));
            if (!used.contains(candidate)) {
                return candidate;
            }
        }

        // 兜底：真撞上整条哈希时补递增序号
        for (int i = 2;; i++) {
            String candidate = appendHashSuffix(baseName, digest.substring(0, 8) + "_" + i);
            if (!used.contains(candidate)) {
                return candidate;
            }
        }
    }

    // 在 64 字符上限内截断前缀并拼上 _<suffixToken>
    private static String appendHashSuffix(String baseName, String suffixToken) {
        String suffix = "_" + suffixToken;
        int maxBase = Math.max(0, 64 - suffix.length());
        String prefix = baseName.length() > maxBase ? baseName.substring(0, maxBase) : baseName;
        return prefix + suffix;
    }

    private static String shortHash(String server, String tool) {
        return Sha256.hex(server + "\u0000" + tool).substring(0, 8);
    }
}
