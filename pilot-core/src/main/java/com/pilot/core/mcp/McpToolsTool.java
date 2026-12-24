package com.pilot.core.mcp;

import com.pilot.core.tool.Availability;
import com.pilot.core.tool.Tool;
import com.pilot.core.tool.ToolRegistry;
import com.pilot.core.tool.ToolSchemas;
import com.pilot.core.tool.ToolSupport;
import lombok.Getter;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * 按需发现 MCP 工具、资源与提示模板的内置工具（{@code mcp_tools}）
 * <p>
 * 通过 {@code Checked} 快照绑定审批与执行之间的配置，防止审批被复用到已变更的启动命令上；
 * 展示与审批文本渲染委托给 {@link McpToolsFormatter}。
 */
public class McpToolsTool implements Tool {

    private final String fence = "MCP-DATA-" + UUID.randomUUID().toString().substring(0, 8); // 随机外部数据结束标记
    private final McpManager manager; // MCP 管理器
    private final Path workspace; // 规范化工作区路径
    private volatile Consumer<List<McpNativeToolAdapter>> nativeToolRegistrar; // 运行期原生延迟工具注册回调

    private final ThreadLocal<Checked> checked = new ThreadLocal<>(); // readOnly 阶段拍下的权限检查快照
    private final ThreadLocal<Checked> approval = new ThreadLocal<>(); // approvalDescription 阶段拍下的审批快照
    private final Map<String, CachedTools> toolListCache = new ConcurrentHashMap<>(); // 按服务器缓存的工具清单快照

    public McpToolsTool(McpManager manager, Path workspace) {
        this(manager, workspace, (Consumer<List<McpNativeToolAdapter>>) null);
    }

    public McpToolsTool(McpManager manager, Path workspace, ToolRegistry registry) {
        this(manager, workspace, registry == null ? null : adapters -> registerDeferredAdapters(registry, adapters));
    }

    public McpToolsTool(McpManager manager, Path workspace,
            Consumer<List<McpNativeToolAdapter>> nativeToolRegistrar) {
        this.manager = manager;
        this.workspace = workspace.toAbsolutePath().normalize();
        this.nativeToolRegistrar = nativeToolRegistrar;
    }

    /**
     * 绑定运行时原生工具注册回调（尾部延迟注册，避免破坏核心工具 KV Cache 前缀）
     */
    public McpToolsTool withNativeToolRegistrar(Consumer<List<McpNativeToolAdapter>> registrar) {
        this.nativeToolRegistrar = registrar;
        return this;
    }

    /**
     * 将发现的 MCP 工具按延迟方式注册进当前注册表，跳过已存在项
     */
    public static int registerDeferredAdapters(ToolRegistry registry, List<McpNativeToolAdapter> adapters) {
        if (registry == null || adapters == null || adapters.isEmpty()) {
            return 0;
        }
        int added = 0;
        for (McpNativeToolAdapter adapter : McpNativeToolAdapter.disambiguate(adapters)) {
            if (registry.find(adapter.name()).isEmpty()) {
                registry.registerDeferred(adapter);
                added++;
            }
        }
        return added;
    }

    @Override
    public String name() {
        return "mcp_tools";
    }

    @Override
    public Map<String, Object> parameters() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("server", ToolSchemas.string("MCP 服务器名；省略且无 query 时列出已配置的服务器，省略但提供 query 时跨已运行服务器联合搜索工具"));
        properties.put("kind", Map.of("type", "string", "enum", List.of("tools", "resources", "prompts"),
                "description", "可选：查询类型（默认 tools；resources 列出或读取资源；prompts 列出或获取提示模板）"));
        properties.put("query", ToolSchemas.string("按名称或描述过滤工具/资源/提示（不区分大小写；不传 server 时跨已运行服务器联合搜索工具）"));
        properties.put("tool", ToolSchemas.string("kind=tools 时给出后返回该工具的完整说明与参数 schema"));
        properties.put("uri", ToolSchemas.string("kind=resources 时给出后读取该 URI 的资源内容"));
        properties.put("prompt", ToolSchemas.string("kind=prompts 时给出后获取该提示模板内容"));
        properties.put("arguments", Map.of("type", "object", "description", "kind=prompts 且指定 prompt 时传入的字符串参数映射"));
        return Map.of("type", "object", "properties", properties, "additionalProperties", false);
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public boolean readOnly(Map<String, Object> args) {
        String server = ToolSupport.stringArg(args, "server");
        checked.remove();
        if (server == null) {
            return true;
        }
        McpManager.Selection selected = manager.selection(workspace, server);
        boolean readOnly = McpTrustPolicy.listingReadOnly(manager, workspace, server, selected);
        boolean trusted = McpTrustPolicy.trusted(manager, workspace, server);
        // 已信任的服务器虽免审批，但仍需由本次快照授予启动权限
        boolean allowStart = !readOnly || trusted;
        checked.set(new Checked(args, selected, allowStart, trusted));
        return readOnly;
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        String server = ToolSupport.stringArg(args, "server");
        return McpTrustPolicy.listingNeedsConfirm(manager, workspace, server);
    }

    @Override
    public boolean approvalRequiredEvenInAuto(Map<String, Object> args) {
        return confirm(args);
    }

    @Override
    public String approvalDescription(Map<String, Object> args) {
        String server = ToolSupport.stringArg(args, "server");
        checked.remove();
        if (server == null) {
            return null;
        }
        McpManager.Selection selected = manager.selection(workspace, server);
        approval.set(new Checked(args, selected, true, false));
        return McpToolsFormatter.approvalDescription(manager, workspace, server, selected.config());
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        String server = ToolSupport.stringArg(args, "server");
        if (server == null) {
            return Map.of();
        }
        McpServerConfig config = manager.selection(workspace, server).config();
        if (config == null || !config.usable()) {
            return Map.of();
        }
        return Map.of("server", server, "configHash", McpTrustStore.hash(config));
    }

    @Override
    public boolean parallelSafe() {
        return false;
    }

    @Override
    public Availability availability() {
        return manager.hasServers(workspace) ? Availability.ready()
                : Availability.unavailable("当前工作区没有配置 MCP 服务器（.mcp.json）");
    }

    @Override
    public String execute(Map<String, Object> args) {
        String server = ToolSupport.stringArg(args, "server");
        String tool = ToolSupport.stringArg(args, "tool");
        String query = ToolSupport.stringArg(args, "query");
        String rawKind = ToolSupport.stringArg(args, "kind");
        String kind = rawKind == null || rawKind.isBlank() ? "tools" : rawKind.strip().toLowerCase(Locale.ROOT);
        String uri = ToolSupport.stringArg(args, "uri");
        String promptName = ToolSupport.stringArg(args, "prompt");
        if (server == null) {
            if ("tools".equals(kind) && query != null && !query.isBlank() && tool == null && uri == null
                    && promptName == null) {
                return searchAcrossRunningServers(query.strip());
            }
            if (tool != null || query != null || uri != null || promptName != null || !"tools".equals(kind)) {
                return "ERROR: 查询工具、资源或提示需要同时给出 server；先不带参数列出服务器";
            }
            return McpToolsFormatter.listServers(manager, workspace);
        }
        Checked guard;
        try {
            guard = consumeGuard(args);
            if (guard == null && !manager.availableForInvocation(workspace, server)) {
                // 缺少权限检查快照时不得顺手启动新进程，避免绕过审批
                return "ERROR: 缺少本次调用的权限检查快照，请重新发起 mcp_tools 调用";
            }
            if (guard != null && guard.isTrustedStart() && !manager.availableForInvocation(workspace, server)
                    && !McpTrustPolicy.trusted(manager, workspace, server)) {
                // 动态信任在检查与执行之间被撤销或改配置时中止启动
                return "ERROR: MCP 权限状态在检查后已变化，未启动服务器；请重新确认";
            }
            if ("resources".equals(kind)) {
                return handleResources(server, uri, query, guard);
            }
            if ("prompts".equals(kind)) {
                return handlePrompts(server, promptName, query, args, guard);
            }
            if (!"tools".equals(kind)) {
                return "ERROR: 不支持的 kind：" + kind + "（仅支持 tools / resources / prompts）";
            }
        } catch (McpException e) {
            toolListCache.remove(server);
            return "ERROR: " + e.getMessage();
        }
        List<McpToolInfo> tools;
        try {
            tools = resolveTools(server, guard);
        } catch (McpException e) {
            toolListCache.remove(server);
            return "ERROR: " + e.getMessage();
        }
        if (tool != null) {
            return tools.stream().filter(info -> info.name().equals(tool)).findFirst()
                    .map(info -> McpToolsFormatter.describeTool(server, info, fence))
                    .orElse("ERROR: 服务器 " + server + " 没有工具 " + tool + "；可用：" + McpToolsFormatter.toolNames(tools));
        }
        return McpToolsFormatter.renderToolList(manager, workspace, server, tools, query, nativeToolRegistrar != null);
    }

    boolean hasCachedRevision(String server, long revision) {
        CachedTools cached = toolListCache.get(server);
        return cached != null && cached.getRevision() == revision;
    }

    private Checked consumeGuard(Map<String, Object> args) {
        Checked inspected = checked.get();
        Checked approved = approval.get();
        checked.remove();
        approval.remove();
        if (approved != null && approved.getArgs() == args) {
            return approved;
        }
        return inspected != null && inspected.getArgs() == args ? inspected : null;
    }

    private List<McpToolInfo> resolveTools(String server, Checked guard) {
        McpClient live = manager.currentRunningClient(workspace, server, guard == null ? null : guard.getSelection());
        List<McpToolInfo> cached = cachedToolsFor(server, live);
        if (cached != null) return cached;
        List<McpToolInfo> fetched = guard == null ? manager.tools(workspace, server)
                : manager.tools(workspace, server, guard.getSelection(), guard.isAllowStart());
        McpClient current = manager.currentRunningClient(workspace, server, null);
        if (current != null && fetched != null) {
            toolListCache.put(server, new CachedTools(current, current.catalogRevision(), List.copyOf(fetched)));
            notifyDiscoveredNativeTools(server, fetched);
        } else {
            toolListCache.remove(server);
        }
        return fetched;
    }

    private List<McpToolInfo> cachedToolsFor(String server, McpClient live) {
        if (live == null) return null;
        CachedTools cached = toolListCache.get(server);
        if (cached != null && cached.getClient() == live && cached.getRevision() == live.catalogRevision()) {
            return cached.getTools();
        }
        return null;
    }

    private void notifyDiscoveredNativeTools(String server, List<McpToolInfo> tools) {
        Consumer<List<McpNativeToolAdapter>> registrar = nativeToolRegistrar;
        if (registrar == null || tools == null || tools.isEmpty()) {
            return;
        }
        List<McpNativeToolAdapter> adapters = new ArrayList<>(tools.size());
        for (McpToolInfo info : tools) {
            adapters.add(new McpNativeToolAdapter(manager, workspace, server, info));
        }
        registrar.accept(McpNativeToolAdapter.disambiguate(adapters));
    }

    private String searchAcrossRunningServers(String query) {
        Map<String, McpServerConfig> configured = manager.servers(workspace);
        if (configured.isEmpty()) {
            return "当前工作区没有配置 MCP 服务器（.mcp.json）。";
        }
        List<String> runningServers = new ArrayList<>();
        for (String name : configured.keySet()) {
            if (manager.running(workspace, name)) {
                runningServers.add(name);
            }
        }
        if (runningServers.isEmpty()) {
            return "当前没有已运行的 MCP 服务器可供跨服搜索（已配置：" + String.join(", ", configured.keySet())
                    + "）。请先调用 mcp_tools(server=\"...\") 启动目标服务器。";
        }
        String[] tokens = query.toLowerCase(Locale.ROOT).split("\\s+");
        List<SearchHit> hits = new ArrayList<>();
        int totalTools = 0;
        for (String srv : runningServers) {
            List<McpToolInfo> tools = manager.knownTools(workspace, srv);
            totalTools += tools.size();
            notifyDiscoveredNativeTools(srv, tools);
            collectMatchingTools(srv, tools, tokens, hits);
        }
        if (hits.isEmpty()) {
            return "在已运行的 " + runningServers.size() + " 个 MCP 服务器（共 " + totalTools + " 个工具）中未找到匹配「" + query
                    + "」的工具；可换关键词或用 mcp_tools(server=\"...\") 启动其他已配置服务器。";
        }
        return McpToolsFormatter.renderSearchHits(manager, workspace, query, hits, nativeToolRegistrar != null);
    }

    private static void collectMatchingTools(String server, List<McpToolInfo> tools, String[] tokens,
            List<SearchHit> hits) {
        String lowerServer = server.toLowerCase(Locale.ROOT);
        for (McpToolInfo info : tools) {
            String haystack = lowerServer + " " + info.name().toLowerCase(Locale.ROOT) + " "
                    + info.description().toLowerCase(Locale.ROOT);
            if (matchesAllTokens(haystack, tokens)) hits.add(new SearchHit(server, info));
        }
    }

    private static boolean matchesAllTokens(String haystack, String[] tokens) {
        for (String token : tokens) {
            if (!token.isEmpty() && !haystack.contains(token)) return false;
        }
        return true;
    }

    private String handleResources(String server, String uri, String query, Checked guard) {
        if (uri != null && !uri.isBlank()) {
            JsonNode result = guard == null ? manager.readResource(workspace, server, uri)
                    : manager.readResource(workspace, server, uri, guard.getSelection(), guard.isAllowStart());
            return McpToolsFormatter.renderResourceContent(server, uri, result, fence);
        }
        List<JsonNode> resources = guard == null ? manager.resources(workspace, server)
                : manager.resources(workspace, server, guard.getSelection(), guard.isAllowStart());
        return McpToolsFormatter.renderResourceList(server, resources, query);
    }

    private String handlePrompts(String server, String promptName, String query, Map<String, Object> args,
            Checked guard) {
        if (promptName == null || promptName.isBlank()) {
            List<JsonNode> prompts = guard == null ? manager.prompts(workspace, server)
                    : manager.prompts(workspace, server, guard.getSelection(), guard.isAllowStart());
            return McpToolsFormatter.renderPromptList(server, prompts, query);
        }
        Map<String, String> promptArgs = extractPromptArguments(args);
        JsonNode result = guard == null ? manager.getPrompt(workspace, server, promptName, promptArgs)
                : manager.getPrompt(workspace, server, promptName, promptArgs, guard.getSelection(),
                        guard.isAllowStart());
        return McpToolsFormatter.renderPromptContent(server, promptName, result, fence);
    }

    private static Map<String, String> extractPromptArguments(Map<String, Object> args) {
        Map<String, String> promptArgs = new LinkedHashMap<>();
        if (args == null || !(args.get("arguments") instanceof Map<?, ?> rawMap)) return promptArgs;
        rawMap.forEach((k, v) -> {
            if (k != null && v != null) promptArgs.put(k.toString(), v.toString());
        });
        return promptArgs;
    }

    @Getter
    static class SearchHit {

        private final String server; // 命中的服务器名
        private final McpToolInfo info; // 命中的工具元数据

        SearchHit(String server, McpToolInfo info) {
            this.server = server;
            this.info = info;
        }
    }

    @Getter
    private static class Checked {

        private final Map<String, Object> args; // 对应的调用参数引用
        private final McpManager.Selection selection; // 权限检查时拍下的配置快照
        private final boolean allowStart; // 是否允许执行期启动服务器
        private final boolean trustedStart; // 是否凭借动态信任获得启动许可

        private Checked(Map<String, Object> args, McpManager.Selection selection, boolean allowStart,
                boolean trustedStart) {
            this.args = args;
            this.selection = selection;
            this.allowStart = allowStart;
            this.trustedStart = trustedStart;
        }
    }

    @Getter
    private static class CachedTools {

        private final McpClient client; // 缓存绑定的客户端实例
        private final long revision; // 对应的工具清单版本号
        private final List<McpToolInfo> tools; // 工具列表不可变快照

        private CachedTools(McpClient client, long revision, List<McpToolInfo> tools) {
            this.client = client;
            this.revision = revision;
            this.tools = tools;
        }
    }
}
