package com.pilot.core.mcp;

import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * MCP 客户端门面：统一封装 initialize、tools/list（含分页与版本缓存）、tools/call、resources 与 prompts 协议调用
 * <p>
 * 底层传输按配置路由到本地 {@link McpStdioTransport} 或远程 {@link McpHttpTransport}。
 */
class McpClient implements AutoCloseable {

    static final String PROTOCOL_VERSION = "2025-06-18"; // 支持的 MCP 协议版本
    private static final int MAX_PAGES = 20; // 分页拉取最大页数上限
    private static final Duration MAX_WAIT = Duration.ofHours(1); // 单次等待硬上限，防止纳秒计算溢出

    private final String name; // 服务器名
    private final McpServerConfig config; // 启动配置快照
    private final Path workdir; // 规范化工作区路径
    private final Path logFile; // stderr 日志路径（可为 null）
    private final ObjectMapper mapper; // JSON 序列化器
    private final String extraPath; // 附加 PATH 目录
    private final AtomicLong ids = new AtomicLong(1); // JSON-RPC 请求 ID 序列
    private final Semaphore slots = new Semaphore(64); // 并发请求信号量
    private final AtomicBoolean closed = new AtomicBoolean(); // 客户端关闭标记
    private final AtomicBoolean explicitlyClosed = new AtomicBoolean(); // 显式关闭标记（用于区分异常崩溃）
    private final AtomicLong toolsRevision = new AtomicLong(); // 工具清单版本号

    private volatile McpStdioTransport stdioTransport; // 本地 stdio 传输句柄
    private volatile McpHttpTransport httpTransport; // 远程 HTTP 传输句柄
    private volatile List<McpToolInfo> tools; // 当前有效工具缓存
    private volatile List<McpToolInfo> lastTools; // 崩溃前最近已知工具快照（供重连策略复用）
    private volatile boolean started; // 是否曾成功完成初始化

    McpClient(String name, McpServerConfig config, Path workdir, Path logFile, ObjectMapper mapper, String extraPath) {
        this.name = name;
        this.config = config;
        this.workdir = canonicalWorkspace(workdir);
        this.logFile = logFile;
        this.mapper = mapper;
        this.extraPath = extraPath == null ? "" : extraPath;
    }

    // 判断客户端是否仍在线：按当前启用的传输类型检查底层通道
    boolean running() {
        if (closed.get()) {
            return false;
        }
        McpHttpTransport remote = httpTransport;
        if (remote != null) {
            return remote.running();
        }
        McpStdioTransport stdio = stdioTransport;
        return stdio != null && stdio.running();
    }

    // 本地 stdio 子进程曾成功启动、未被主动关闭却已掉线，才算异常崩溃
    boolean crashed() {
        return started && !config.isRemote() && !explicitlyClosed.get() && !running();
    }

    // 返回当前缓存工具；若子进程刚崩掉则回退到崩溃前那份快照，方便重连前做策略核对
    List<McpToolInfo> lastKnownTools() {
        List<McpToolInfo> current = tools != null ? tools : lastTools;
        return current == null ? List.of() : current;
    }

    // 尽量解析真实路径（展开软链），目录尚不存在时退回绝对归一化路径
    static Path canonicalWorkspace(Path workspace) {
        try {
            return workspace.toRealPath();
        } catch (IOException e) {
            return workspace.toAbsolutePath().normalize();
        }
    }

    boolean matchesWorkspace(Path workspace) {
        return workdir.equals(workspace);
    }

    boolean matches(McpServerConfig current, String path) {
        return config.equals(current) && extraPath.equals(path == null ? "" : path);
    }

    long catalogRevision() {
        return toolsRevision.get();
    }

    List<McpToolInfo> cachedTools() {
        List<McpToolInfo> current = tools;
        return current == null ? List.of() : current;
    }

    /**
     * 启动底层传输并完成 MCP initialize 握手，任何一步失败立刻回收进程/连接防泄漏
     */
    void start(Duration timeout) {
        Checks.isTrue(!closed.get() && stdioTransport == null && httpTransport == null,
                () -> new McpException("MCP 客户端不能重复启动"));
        long deadline = deadline(timeout);

        // 远程 HTTP 传输由 McpHttpTransport 自己发 initialize + initialized
        if (config.isRemote()) {
            McpHttpTransport transport = new McpHttpTransport(name, config, mapper, this::invalidateTools);
            httpTransport = transport;
            try {
                transport.start(ids.getAndIncrement(), McpAppResource.initializeParams(PROTOCOL_VERSION), deadline);
                started = true;
            } catch (McpException e) {
                close();
                throw e;
            }
            return;
        }

        // 本地 stdio：先拉起子进程，再按协议顺序完成 initialize 请求和 initialized 通知
        McpStdioTransport transport = new McpStdioTransport(name, config, workdir, logFile, mapper, extraPath,
                this::invalidateTools, this::onTransportTerminated);
        stdioTransport = transport;
        transport.startProcess();
        try {
            request("initialize", McpAppResource.initializeParams(PROTOCOL_VERSION), remainingDuration(deadline));
            transport.sendNotification("notifications/initialized", deadline);
            started = true;
        } catch (McpException e) {
            close();
            throw e;
        }
    }

    /**
     * 拉取并缓存服务器声明的全部工具（自动处理分页、总字节与工具数量上限）
     */
    List<McpToolInfo> tools(Duration timeout) {
        List<McpToolInfo> cached = tools;
        if (cached != null) {
            return cached;
        }

        // 先拍下当前版本号；拉取期间若服务端推送了 tools/list_changed，绝不把旧结果写进缓存
        long revision = toolsRevision.get();
        List<McpToolInfo> all = new ArrayList<>();
        long deadline = deadline(timeout);
        long bytes = 0;
        Set<String> cursors = new HashSet<>();
        String cursor = null;

        // 翻页拉取全部工具，同时卡住总页数、累计字节和重复游标，防坏服务器把客户端拖进死循环
        for (int page = 0; page < MAX_PAGES; page++) {
            Map<String, Object> params = new LinkedHashMap<>();
            if (cursor != null) {
                params.put("cursor", cursor);
            }
            JsonNode result = request("tools/list", params, remainingDuration(deadline));
            bytes += mapper.writeValueAsBytes(result).length;
            Checks.isTrue(bytes <= McpJson.MAX_FRAME_BYTES, () -> new McpException("MCP 工具发现累计数据超过大小上限，未缓存不完整列表"));
            appendToolPage(result.path("tools"), all);
            cursor = result.path("nextCursor").asString("");
            if (cursor.isBlank()) {
                List<McpToolInfo> discovered = List.copyOf(all);
                synchronized (toolsRevision) {
                    Checks.isTrue(toolsRevision.get() == revision, () -> new McpException("MCP 工具列表在发现期间已变化，请重新查询"));
                    tools = discovered;
                    lastTools = discovered;
                }
                return discovered;
            }
            Checks.isTrue(cursors.add(cursor), () -> new McpException("MCP 工具分页游标重复，未缓存不完整列表"));
        }
        throw new McpException("MCP 工具分页超过上限，未缓存不完整列表");
    }

    // 解析单页 tools 数组并追加到列表，超过 1000 个直接中断防内存失控
    private static void appendToolPage(JsonNode toolsNode, List<McpToolInfo> all) {
        for (JsonNode item : toolsNode) {
            Checks.isTrue(all.size() < 1000, () -> new McpException("MCP 工具数量超过上限（1000），未缓存不完整列表"));
            String toolName = item.path("name").asString("");
            if (toolName.isBlank()) continue;
            boolean readOnly = item.path("annotations").path("readOnlyHint").asBoolean(false);
            McpToolInfo.UiMeta ui = McpToolInfo.UiMeta.fromToolMeta(item.path("_meta"));
            all.add(new McpToolInfo(toolName, item.path("description").asString(""), item.path("inputSchema"),
                    readOnly, item.path("annotations"), ui));
        }
    }

    // 发起 tools/call 远程或本地工具调用
    JsonNode call(String tool, Map<String, Object> arguments, Duration timeout) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", tool);
        params.put("arguments", arguments == null ? Map.of() : arguments);
        return request("tools/call", params, timeout);
    }

    List<JsonNode> resources(Duration timeout) {
        return paginatedList("resources/list", "resources", timeout);
    }

    // 按原始 URI 发起 resources/read 请求
    JsonNode readResource(String uri, Duration timeout) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("uri", uri);
        return request("resources/read", params, timeout);
    }

    McpAppResource readResource(String uri) {
        return readAppResource(uri, declaredUiUris(), McpManager.LIST_TIMEOUT);
    }

    // 先做 URI 安全校验，再读远端资源并按只读白名单清洗成 McpAppResource
    McpAppResource readAppResource(String uri, Set<String> declaredUris, Duration timeout) {
        String validated = McpAppResource.validateUri(uri, declaredUris);
        JsonNode result = readResource(validated, timeout);
        return McpAppResource.parse(validated, result);
    }

    List<JsonNode> prompts(Duration timeout) {
        return paginatedList("prompts/list", "prompts", timeout);
    }

    // 调用 prompts/get 获取指定提示模板内容
    JsonNode getPrompt(String promptName, Map<String, String> arguments, Duration timeout) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", promptName);
        if (arguments != null && !arguments.isEmpty()) {
            params.put("arguments", arguments);
        }
        return request("prompts/get", params, timeout);
    }

    // 主动关闭客户端：标记 explicitlyClosed 避免被误判成崩溃
    @Override
    public void close() {
        explicitlyClosed.set(true);
        lastTools = null;
        terminate(new McpException("MCP 服务器 " + name + " 已关闭"));
    }

    // 清理已经崩溃的旧句柄，供重连逻辑接管
    void closeCrashed() {
        lastTools = null;
        terminate(new McpException("MCP 服务器 " + name + " 正在重连"));
    }

    ProcessHandle handle() {
        McpStdioTransport stdio = stdioTransport;
        return stdio == null ? null : stdio.handle();
    }

    static String resolveCommand(String command, boolean windows, String path) {
        return McpStdioTransport.resolveCommand(command, windows, path);
    }

    static long deadline(Duration timeout) {
        return System.nanoTime() + Math.max(1, Math.min(MAX_WAIT.toNanos(), timeout.toNanos()));
    }

    static long remaining(long deadline) {
        return Math.max(1, deadline - System.nanoTime());
    }

    private static Duration remainingDuration(long deadline) {
        return Duration.ofNanos(remaining(deadline));
    }

    // 收集已缓存工具声明过的 UI 资源 URI，供非 ui:// 协议做白名单兜底校验
    private Set<String> declaredUiUris() {
        Set<String> uris = new HashSet<>();
        for (McpToolInfo info : cachedTools()) {
            if (info.ui() != null && !info.ui().resourceUri().isBlank()) {
                uris.add(info.ui().resourceUri());
            }
        }
        return uris;
    }

    // 通用 MCP 分页拉取（用于 resources/list 和 prompts/list），受总页数、1000 条和 8 MiB 上限约束
    private List<JsonNode> paginatedList(String method, String arrayField, Duration timeout) {
        List<JsonNode> items = new ArrayList<>();
        long deadline = deadline(timeout);
        long bytes = 0;
        Set<String> cursors = new HashSet<>();
        String cursor = null;

        // 逐页翻取，出现重复游标或超字节上限就报错，条数到 1000 直接截断返回
        for (int page = 0; page < MAX_PAGES; page++) {
            Map<String, Object> params = new LinkedHashMap<>();
            if (cursor != null) {
                params.put("cursor", cursor);
            }
            JsonNode result = request(method, params, remainingDuration(deadline));
            bytes += mapper.writeValueAsBytes(result).length;
            Checks.isTrue(bytes <= McpJson.MAX_FRAME_BYTES, () -> new McpException("MCP " + method + " 累计数据超过大小上限"));
            if (appendLimitedItems(result.path(arrayField), items)) return List.copyOf(items);
            cursor = result.path("nextCursor").asString("");
            if (cursor.isBlank()) {
                return List.copyOf(items);
            }
            Checks.isTrue(cursors.add(cursor), () -> new McpException("MCP " + method + " 分页游标重复"));
        }
        return List.copyOf(items);
    }

    // 往结果集追加条目，达到 1000 条上限时返回 true 通知外层停止翻页
    private static boolean appendLimitedItems(JsonNode arrayNode, List<JsonNode> items) {
        for (JsonNode item : arrayNode) {
            if (items.size() >= 1000) return true;
            items.add(item);
        }
        return false;
    }

    // 受 64 并发槽位保护的统一 JSON-RPC 请求入口，按配置分发给 HTTP 或 stdio 传输
    private JsonNode request(String method, Map<String, Object> params, Duration timeout) {
        long deadline = deadline(timeout);
        Checks.isTrue(slots.tryAcquire(), () -> new McpException("MCP 并发请求已达上限，尚未发送本次请求"));
        long id = ids.getAndIncrement();
        try {
            McpHttpTransport remote = httpTransport;
            if (remote != null) return requestRemote(remote, id, method, params, deadline);
            McpStdioTransport stdio = stdioTransport;
            Checks.isNotNull(stdio, () -> new McpException("MCP 服务器 " + name + " 未运行"));
            return stdio.request(id, method, params, deadline);
        } finally {
            slots.release();
        }
    }

    // 发远程 HTTP 请求，用 dispatched 追踪报文是否已发出，便于失败时提醒外部副作用可能已发生
    private static JsonNode requestRemote(McpHttpTransport remote, long id, String method, Map<String, Object> params,
            long deadline) {
        AtomicBoolean dispatched = new AtomicBoolean();
        try {
            return remote.request(id, method, params, deadline, dispatched);
        } catch (McpException failure) {
            throw outcome(failure, method, dispatched.get());
        }
    }

    // tools/call 已经发出后才超时或断连时，把错误包装成「结果未确认」，阻止上层盲目重试造成重复写操作
    static McpException outcome(McpException failure, String method, boolean dispatched) {
        return dispatched && "tools/call".equals(method)
                ? new McpException("结果未确认：" + failure.getMessage()
                        + "。外部操作可能已经执行；停止等待或关闭连接不代表操作已撤销，请先核对外部结果，不要自动重试。", true)
                : failure;
    }

    // 收到服务端 tools/list_changed 通知后递增版本号并清空工具缓存
    private void invalidateTools() {
        synchronized (toolsRevision) {
            toolsRevision.incrementAndGet();
            tools = null;
            lastTools = null;
        }
    }

    // 底层传输意外结束时的回调：标关闭并清缓存
    private void onTransportTerminated() {
        closed.set(true);
        tools = null;
    }

    // 统一终止远程 HTTP 与本地 stdio 传输，让所有在途请求快速失败
    private void terminate(McpException failure) {
        closed.set(true);
        tools = null;
        McpHttpTransport remote = httpTransport;
        httpTransport = null;
        if (remote != null) {
            remote.close();
        }
        McpStdioTransport stdio = stdioTransport;
        if (stdio != null) {
            stdio.terminate(failure);
        }
    }
}
