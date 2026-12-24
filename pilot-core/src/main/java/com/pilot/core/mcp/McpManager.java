package com.pilot.core.mcp;

import com.pilot.core.util.FileTrees;
import com.pilot.kit.util.Checks;
import lombok.EqualsAndHashCode;
import lombok.Getter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * MCP 服务器的配置与生命周期门面
 * <p>
 * 协调配置加载（{@link McpServerConfigLoader}）、客户端连接池（{@link McpClientPool}）
 * 与信任钉住策略（{@link McpTrustCoordinator}），对外提供统一的工具发现、调用与用户配置读写入口。
 */
public class McpManager implements AutoCloseable {

    static final Duration START_TIMEOUT = Duration.ofSeconds(40); // 客户端启动与初始化超时
    static final Duration LIST_TIMEOUT = Duration.ofSeconds(20); // 工具/资源/提示清单拉取超时
    static final Duration CALL_TIMEOUT = Duration.ofSeconds(120); // 单次工具调用超时

    /**
     * 提供额外 MCP 配置文件列表（如已启用插件包的 {@code mcp.json}），优先级低于用户级与工作区配置
     */
    @FunctionalInterface
    public interface ExtraConfigProvider {
        List<Path> configFiles(Path workspace);
    }

    @Getter
    static class Selection {

        private final McpServerConfig config; // 生效的服务器配置
        private final String extraPath; // 本次选取对应的附加 PATH
        private final McpClient client; // 当前已缓存的客户端句柄（可能为 null）
        private final Path workspace; // 规范化工作区路径

        Selection(McpServerConfig config, String extraPath, McpClient client, Path workspace) {
            this.config = config;
            this.extraPath = extraPath;
            this.client = client;
            this.workspace = workspace;
        }

        McpServerConfig config() {
            return config;
        }

        String extraPath() {
            return extraPath;
        }

        McpClient client() {
            return client;
        }

        Path workspace() {
            return workspace;
        }
    }

    @Getter
    @EqualsAndHashCode
    static class ReadOnlyGrant {

        private final McpClient client; // 授权绑定的客户端实例
        private final McpPermissionPolicy policy; // 授权绑定的静态权限策略
        private final List<McpToolInfo> tools; // 授权时刻的工具清单快照
        private final long revision; // 授权时刻的工具清单版本号

        ReadOnlyGrant(McpClient client, McpPermissionPolicy policy, List<McpToolInfo> tools, long revision) {
            this.client = client;
            this.policy = policy;
            this.tools = tools;
            this.revision = revision;
        }

        McpClient client() {
            return client;
        }

        McpPermissionPolicy policy() {
            return policy;
        }

        List<McpToolInfo> tools() {
            return tools;
        }

        long revision() {
            return revision;
        }
    }

    private final ObjectMapper mapper; // JSON 序列化器
    private final Path userConfig; // 用户级配置文件路径（可为 null）
    private final Supplier<String> extraPath; // 附加 PATH 目录提供器
    private final McpTrustStore trustStore; // 信任记录存储（可为 null）
    private final McpServerConfigLoader configLoader; // 配置文件读取与策略解析器
    private final McpClientPool pool; // 活跃客户端连接池
    private final Map<String, String> notes = new ConcurrentHashMap<>(); // 最近一次工具定义漂移说明
    private volatile ExtraConfigProvider extraConfigProvider = workspace -> List.of(); // 插件附加配置提供器

    public McpManager(ObjectMapper mapper, Path userConfig, Path logDir, Supplier<String> extraPath) {
        this(mapper, userConfig, logDir, extraPath, null);
    }

    public McpManager(ObjectMapper mapper, Path userConfig, Path logDir, Supplier<String> extraPath,
            McpTrustStore trustStore) {
        this(mapper, userConfig, logDir, extraPath, trustStore, System::getenv);
    }

    McpManager(ObjectMapper mapper, Path userConfig, Path logDir, Supplier<String> extraPath, McpTrustStore trustStore,
            Function<String, String> envLookup) {
        this.mapper = mapper;
        this.userConfig = userConfig;
        this.extraPath = extraPath == null ? () -> "" : extraPath;
        this.trustStore = trustStore;
        this.configLoader = new McpServerConfigLoader(mapper, userConfig,
                envLookup == null ? System::getenv : envLookup);
        this.pool = new McpClientPool(mapper, logDir);
    }

    /**
     * 挂载附加 MCP 配置文件提供器（例如已启用的插件包 {@code mcp.json}）
     */
    public McpManager withExtraConfigs(ExtraConfigProvider provider) {
        this.extraConfigProvider = provider == null ? workspace -> List.of() : provider;
        return this;
    }

    public Map<String, McpServerConfig> servers(Path workspace) {
        return configLoader.mergedServers(workspace, extraConfigProvider);
    }

    public boolean hasServers(Path workspace) {
        return !servers(workspace).isEmpty();
    }

    public boolean configurationChanged(Path workspace, String server) {
        Selection selected = selection(workspace, server);
        return selected.client() != null && !isCurrent(selected);
    }

    public boolean running(Path workspace, String server) {
        Selection selected = selection(workspace, server);
        return isCurrent(selected) && selected.client().running();
    }

    public String failure(Path workspace, String server) {
        return pool.failure(key(workspace, server));
    }

    public McpTrustStore trustStore() {
        return trustStore;
    }

    public JsonNode readUserConfig() {
        return configLoader.readUserConfig();
    }

    public boolean userConfigReadable() {
        return configLoader.userConfigReadable();
    }

    /**
     * 串行执行用户级配置的读-改-写，避免并发修改互相覆盖
     */
    public synchronized <T> T updateUserConfig(Function<ObjectNode, T> mutation) throws IOException {
        Checks.isTrue(userConfigReadable(), () -> new IOException("用户级 MCP 配置无法解析，请先修复或备份后重试；本次未写入"));
        ObjectNode root = (ObjectNode) readUserConfig();
        T result = mutation.apply(root);
        saveUserConfig(root);
        return result;
    }

    public boolean definedInUserConfig(String server) {
        return readUserConfig().path("mcpServers").has(server);
    }

    public boolean definedInWorkspaceConfig(Path workspace, String server) {
        return configLoader.loadWorkspace(workspace).containsKey(server);
    }

    /**
     * 原子写回用户级配置并淘汰配置已发生变化的活跃客户端
     */
    public synchronized void saveUserConfig(JsonNode root) throws IOException {
        Map<String, McpServerConfig> before = configLoader.loadUser();
        Checks.isNotNull(root, "用户级 MCP 配置根节点不能为空");
        Checks.isNotNull(userConfig, () -> new IOException("没有配置用户级 mcp.json 的路径"));
        Path absolute = userConfig.toAbsolutePath();
        byte[] bytes = mapper.writeValueAsBytes(root);
        Checks.isTrue(bytes.length <= McpJson.MAX_CONFIG_BYTES,
                () -> new McpException("MCP 用户级配置超过 1 MiB 上限，请精简后重试；本次未写入"));
        FileTrees.writeAtomic(absolute, bytes);
        pool.retireChangedServers(before, configLoader.loadUser());
    }

    public String trustNote(Path workspace, String server) {
        return notes.get(key(workspace, server));
    }

    public String trustState(Path workspace, String server) {
        return McpTrustCoordinator.trustState(this, trustStore, workspace, server);
    }

    public boolean pinIfRunning(Path workspace, String server) {
        return McpTrustCoordinator.pinIfRunning(this, trustStore, workspace, server);
    }

    /**
     * 仅返回当前运行连接的缓存工具清单，权限检查不得隐式触发远端发现
     */
    public List<McpToolInfo> knownTools(Path workspace, String server) {
        Selection selected = selection(workspace, server);
        return isCurrent(selected) && selected.client().running() ? selected.client().cachedTools() : List.of();
    }

    public List<McpToolInfo> tools(Path workspace, String server) {
        return client(workspace, server).tools(LIST_TIMEOUT);
    }

    public List<JsonNode> resources(Path workspace, String server) {
        return client(workspace, server).resources(LIST_TIMEOUT);
    }

    public JsonNode readResource(Path workspace, String server, String uri) {
        return client(workspace, server).readResource(uri, LIST_TIMEOUT);
    }

    public boolean isTrusted(Path workspace, String server) {
        return McpTrustPolicy.trusted(this, workspace, server);
    }

    public List<McpToolInfo> trustedUiTools(Path workspace, String server) {
        return McpTrustCoordinator.trustedUiTools(this, trustedAppClient(workspace, server), workspace, server);
    }

    public McpAppResource readAppResource(Path workspace, String server, String uri) {
        return McpTrustCoordinator.readAppResource(this, trustedAppClient(workspace, server), workspace, server, uri);
    }

    public List<JsonNode> prompts(Path workspace, String server) {
        return client(workspace, server).prompts(LIST_TIMEOUT);
    }

    public JsonNode getPrompt(Path workspace, String server, String promptName, Map<String, String> arguments) {
        return client(workspace, server).getPrompt(promptName, arguments, LIST_TIMEOUT);
    }

    /**
     * 为当前工作区已运行（或可自动重连）的服务器工具生成带精简 Schema 的延迟适配器并消除重名冲突
     */
    public List<McpNativeToolAdapter> runningNativeTools(Path workspace) {
        List<McpNativeToolAdapter> adapters = new ArrayList<>();
        for (String server : servers(workspace).keySet()) {
            if (!availableForInvocation(workspace, server)) {
                continue;
            }
            for (McpToolInfo info : knownToolsForPolicy(workspace, server)) {
                adapters.add(new McpNativeToolAdapter(this, workspace, server, info));
            }
        }
        return McpNativeToolAdapter.disambiguate(adapters);
    }

    @Override
    public synchronized void close() {
        pool.closeAll();
        notes.clear();
    }

    // 汇总当前工作区下某服务器的生效配置、附加 PATH 与池内已有客户端，给后续校验提供统一快照
    Selection selection(Path workspace, String server) {
        McpServerConfig config = configLoader.resolveEffectiveConfig(workspace, server, extraConfigProvider);
        String extra = Objects.toString(extraPath.get(), "");
        Path canonicalWorkspace = McpClient.canonicalWorkspace(workspace);
        McpClient active = pool.inspectClient(key(workspace, server), config, extra, canonicalWorkspace);
        return new Selection(config, extra, active, canonicalWorkspace);
    }

    // 判断池内已有客户端是否与当前配置、PATH 和工作区完全对得上
    static boolean isCurrent(Selection selected) {
        return selected.client() != null && selected.config() != null && selected.config().usable()
                && selected.client().matches(selected.config(), selected.extraPath())
                && selected.client().matchesWorkspace(selected.workspace());
    }

    McpClient client(Path workspace, String server) {
        return client(workspace, server, selection(workspace, server), true);
    }

    // 正在运行或刚崩溃可自动重连的当前连接都允许参与调用
    boolean availableForInvocation(Path workspace, String server) {
        Selection selected = selection(workspace, server);
        return isCurrent(selected) && (selected.client().running() || selected.client().crashed());
    }

    // 只返回已经在线的客户端，不触发冷启动；带 expected 时校验配置没漂移
    McpClient currentRunningClient(Path workspace, String server, Selection expected) {
        if (pool.isClosed()) {
            return null;
        }
        Selection selected = selection(workspace, server);
        if (expected != null) {
            McpClientPool.validateExpected(selected, expected);
        }
        return isCurrent(selected) && selected.client().running() ? selected.client() : null;
    }

    // 供权限策略判定读取工具清单：允许沿用崩溃前快照，避免刚掉线就被误判成未知工具
    List<McpToolInfo> knownToolsForPolicy(Path workspace, String server) {
        Selection selected = selection(workspace, server);
        return isCurrent(selected) && (selected.client().running() || selected.client().crashed())
                ? selected.client().lastKnownTools() : List.of();
    }

    List<McpToolInfo> tools(Path workspace, String server, Selection expected, boolean allowStart) {
        return client(workspace, server, expected, allowStart).tools(LIST_TIMEOUT);
    }

    List<JsonNode> resources(Path workspace, String server, Selection expected, boolean allowStart) {
        return client(workspace, server, expected, allowStart).resources(LIST_TIMEOUT);
    }

    JsonNode readResource(Path workspace, String server, String uri, Selection expected, boolean allowStart) {
        return client(workspace, server, expected, allowStart).readResource(uri, LIST_TIMEOUT);
    }

    List<JsonNode> prompts(Path workspace, String server, Selection expected, boolean allowStart) {
        return client(workspace, server, expected, allowStart).prompts(LIST_TIMEOUT);
    }

    JsonNode getPrompt(Path workspace, String server, String promptName, Map<String, String> arguments,
            Selection expected, boolean allowStart) {
        return client(workspace, server, expected, allowStart).getPrompt(promptName, arguments, LIST_TIMEOUT);
    }

    McpPermissionPolicy permissionPolicy(Path workspace, String server) {
        return permissionPolicy(server, selection(workspace, server));
    }

    // 若本地静态策略认定某工具只读，则拍下一份带客户端与工具版本号的凭证，供调用前二次复核
    ReadOnlyGrant readOnlyGrant(Path workspace, String server, String tool) {
        Selection selected = selection(workspace, server);
        if (!isCurrent(selected) || !(selected.client().running() || selected.client().crashed())) {
            return null;
        }
        McpPermissionPolicy policy = permissionPolicy(server, selected);
        long revision = selected.client().catalogRevision();
        List<McpToolInfo> tools = selected.client().lastKnownTools();
        return tools.stream().anyMatch(info -> info.name().equals(tool) && policy.readOnly(info))
                ? new ReadOnlyGrant(selected.client(), policy, tools, revision) : null;
    }

    JsonNode call(Path workspace, String server, String tool, Map<String, Object> arguments) {
        return call(workspace, server, tool, arguments, null);
    }

    // 执行 MCP 工具调用：绝不在此冷启动未知服务器，并在真正发包前复核只读授权凭证没失效
    JsonNode call(Path workspace, String server, String tool, Map<String, Object> arguments, ReadOnlyGrant grant) {
        Selection before = selection(workspace, server);
        boolean crashedBefore = before.client() != null && before.client().crashed();
        McpClient client = client(workspace, server, before, false);
        Checks.isTrue(
                McpTrustCoordinator.grantMatchesAfterCallStart(this, workspace, server, tool, grant, client,
                        crashedBefore),
                () -> new McpException("MCP 本地只读策略、连接或工具列表已变化，请重新检查权限；未执行本次调用"));
        return client.call(tool, arguments, CALL_TIMEOUT);
    }

    // 仅对当前有效连接读取用户级 pilotPermissions，其余一律降级为 UNTRUSTED
    private McpPermissionPolicy permissionPolicy(String server, Selection selected) {
        if (!isCurrent(selected) || !(selected.client().running() || selected.client().crashed())) {
            return McpPermissionPolicy.UNTRUSTED;
        }
        return configLoader.resolvePermissionPolicy(server, selected);
    }

    // 获取只读 UI 视图专用客户端：必须先通过服务器信任与配置哈希校验
    private McpClient trustedAppClient(Path workspace, String server) {
        Selection selected = selection(workspace, server);
        McpClientPool.requireUsable(server, selected.config());
        Checks.isTrue(McpTrustPolicy.trusted(this, workspace, server),
                () -> new McpException("MCP 服务器 " + server + " 尚未受信任或配置哈希已变化，已拒绝只读 UI 访问"));
        return client(workspace, server, selected, true);
    }

    // 通过连接池获取或启动客户端，启动成功后顺带刷新信任记录与漂移备注
    private McpClient client(Path workspace, String server, Selection expected, boolean allowStart) {
        String clientKey = key(workspace, server);
        return pool.acquire(workspace, server, clientKey, expected, allowStart,
                () -> selection(workspace, server),
                (config, declared) -> McpTrustCoordinator.noteTrust(trustStore, notes, clientKey, workspace, server,
                        config, declared));
    }

    private static String key(Path workspace, String server) {
        return workspace.toAbsolutePath().normalize() + "\u0000" + server;
    }
}
