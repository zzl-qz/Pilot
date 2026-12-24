package com.pilot.core.mcp;

import com.pilot.kit.util.Checks;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * MCP 活跃客户端连接池：管理按（工作区, 服务器名）隔离的进程/HTTP 句柄、串行启动锁、配置变更淘汰与退出回收
 */
class McpClientPool {

    private final ObjectMapper mapper; // JSON 序列化器
    private final Path logDir; // stderr 日志目录（可为 null）
    private final Map<String, McpClient> clients = new ConcurrentHashMap<>(); // 活跃客户端池
    private final Map<String, Object> clientLocks = new ConcurrentHashMap<>(); // 按服务器隔离的启动锁
    private final Map<String, String> failures = new ConcurrentHashMap<>(); // 最近一次启动失败原因
    private volatile boolean closed; // 连接池关闭标记

    McpClientPool(ObjectMapper mapper, Path logDir) {
        this.mapper = mapper;
        this.logDir = logDir;
    }

    boolean isClosed() {
        return closed;
    }

    String failure(String clientKey) {
        return failures.get(clientKey);
    }

    /**
     * 检查当前缓存客户端是否与最新配置和工作区匹配，不匹配时立即停用或丢弃旧句柄
     */
    McpClient inspectClient(String clientKey, McpServerConfig config, String extraPath, Path canonicalWorkspace) {
        McpClient cached = clients.get(clientKey);
        if (cached == null) return null;
        if (config == null || !config.usable()) {
            discard(clientKey, cached);
        } else if (!cached.matches(config, extraPath) || !cached.matchesWorkspace(canonicalWorkspace)) {
            // 配置变更后立即关闭旧连接防泄漏，同时保留已停用句柄供状态页展示“配置已变更”
            cached.close();
        }
        return clients.get(clientKey);
    }

    /**
     * 在单服务器锁内获取运行中客户端，必要时按权限校验结果启动或重连
     */
    McpClient acquire(Path workspace, String server, String clientKey, McpManager.Selection expected,
            boolean allowStart, Supplier<McpManager.Selection> selector,
            BiConsumer<McpServerConfig, List<McpToolInfo>> onStarted) {
        synchronized (clientLocks.computeIfAbsent(clientKey, ignored -> new Object())) {
            return acquireLocked(workspace, server, clientKey, expected, allowStart, selector, onStarted);
        }
    }

    /**
     * 用户级配置更新后，淘汰配置已变化的服务器句柄
     */
    void retireChangedServers(Map<String, McpServerConfig> before, Map<String, McpServerConfig> after) {
        before.forEach((server, config) -> {
            if (Objects.equals(config, after.get(server))) return;
            discardServerClients(server);
        });
    }

    // 按服务器名后缀精准淘汰所有工作区下该服务器的旧客户端
    private void discardServerClients(String server) {
        String suffix = "\u0000" + server;
        clients.forEach((clientKey, client) -> {
            if (clientKey.endsWith(suffix)) discard(clientKey, client);
        });
    }

    /**
     * 关闭全部活跃客户端并等待本地子进程真正退出，避免 Windows 残留目录句柄
     */
    synchronized void closeAll() {
        // 先收集句柄再关闭：terminate 会把进程引用置空
        List<ProcessHandle> handles = new ArrayList<>();
        for (McpClient client : clients.values()) {
            ProcessHandle handle = client.handle();
            if (handle != null) {
                handles.add(handle);
            }
        }
        closed = true;
        clients.values().forEach(McpClient::close);
        clients.clear();
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        for (ProcessHandle handle : handles) {
            long remaining = (deadline - System.nanoTime()) / 1_000_000L;
            if (remaining <= 0) {
                break;
            }
            try {
                handle.onExit().get(remaining, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (ExecutionException | TimeoutException e) {
                // 已退出或超时均不阻塞关闭流程
            }
        }
    }

    // 复核拿锁前后配置、PATH 和工作区没被偷改，防审批与执行之间出现 TOCTOU 漂移
    static void validateExpected(McpManager.Selection selected, McpManager.Selection expected) {
        Checks.isTrue(
                Objects.equals(selected.config(), expected.config())
                        && selected.extraPath().equals(expected.extraPath())
                        && selected.workspace().equals(expected.workspace()),
                () -> new McpException("MCP 配置在权限检查后已变化，请重新发现并确认启动配置"));
    }

    // 校验服务器已配置且配置合法可用
    static McpServerConfig requireUsable(String server, McpServerConfig config) {
        Checks.isNotNull(config, () -> new McpException("没有名为 " + server + " 的 MCP 服务器；请先用 mcp_tools 查看配置"));
        Checks.isTrue(config.usable(), () -> new McpException(
                "MCP 服务器 " + server + " 无法使用：" + (config.unsupported() == null ? "缺少 command" : config.unsupported())));
        return config;
    }

    // 在单服务器锁内复核状态：能复用活连接就直接返回，否则清理失效句柄并按需拉起新客户端
    private McpClient acquireLocked(Path workspace, String server, String clientKey, McpManager.Selection expected,
            boolean allowStart, Supplier<McpManager.Selection> selector,
            BiConsumer<McpServerConfig, List<McpToolInfo>> onStarted) {
        Checks.isTrue(!closed, () -> new McpException("MCP 管理器已关闭"));
        McpManager.Selection selected = selector.get();
        validateExpected(selected, expected);
        McpServerConfig config = requireUsable(server, selected.config());
        McpClient existing = retireStaleClient(server, clientKey, selected, allowStart);
        validateRunningPermission(existing, expected, allowStart);
        if (existing != null && existing.running()) return existing;
        closeInactiveClient(existing);
        return startClient(workspace, server, clientKey, selected, config, selector, onStarted);
    }

    // 淘汰配置已过期的旧连接；不允许冷启动时顺手关停旧连接并报错，提示重新发现
    private McpClient retireStaleClient(String server, String clientKey, McpManager.Selection selected,
            boolean allowStart) {
        McpClient existing = selected.client();
        if (existing == null || McpManager.isCurrent(selected)) return existing;
        if (!allowStart) {
            existing.close();
            throw new McpException("MCP 服务器 " + server + " 配置已变更，旧连接已停用；请先用 mcp_tools 重新发现工具后再按新配置启动");
        }
        discard(clientKey, existing);
        return null;
    }

    // 回收不再活跃的旧句柄（崩溃重连和普通停用分开收尾）
    private static void closeInactiveClient(McpClient existing) {
        if (existing == null) return;
        if (existing.crashed()) {
            existing.closeCrashed();
        } else {
            existing.close();
        }
    }

    // 当调用方不具备冷启动权限时，只放行复查前已在跑（或刚崩溃待重连）的同一个连接
    private void validateRunningPermission(McpClient existing, McpManager.Selection expected, boolean allowStart) {
        boolean sameOrCrashedReconnect = existing != null
                && (existing == expected.client() || (expected.client() != null && expected.client().crashed()))
                && (existing.running() || existing.crashed());
        Checks.isTrue(allowStart || sameOrCrashedReconnect,
                () -> new McpException("MCP 连接状态已变化或尚未启动；请先用 mcp_tools 重新发现并按权限确认，未执行本次调用"));
    }

    // 真正拉起新 MCP 客户端：完成握手、拉全量工具、二次校验配置未漂移后再挂进连接池
    private McpClient startClient(Path workspace, String server, String clientKey, McpManager.Selection selected,
            McpServerConfig config, Supplier<McpManager.Selection> selector,
            BiConsumer<McpServerConfig, List<McpToolInfo>> onStarted) {
        Path log = logDir == null ? null : logDir.resolve(safe(server) + ".log");
        McpClient fresh = new McpClient(server, config, workspace, log, mapper, selected.extraPath());

        // 启动、握手、拉工具清单并再次确认配置没被中途修改，失败则清理进程并记下失败原因
        try {
            fresh.start(McpManager.START_TIMEOUT);
            List<McpToolInfo> declared = fresh.tools(McpManager.LIST_TIMEOUT);
            McpManager.Selection after = selector.get();
            validateExpected(after, new McpManager.Selection(config, selected.extraPath(), null, selected.workspace()));
            onStarted.accept(config, declared);
        } catch (McpException e) {
            fresh.close();
            clients.remove(clientKey);
            failures.put(clientKey, e.getMessage());
            throw e;
        }

        // 入池后立刻再看一眼连接池是不是在启动期间被关掉了，防止孤儿进程漏网
        failures.remove(clientKey);
        clients.put(clientKey, fresh);
        if (closed) {
            discard(clientKey, fresh);
            throw new McpException("MCP 管理器已关闭");
        }
        return fresh;
    }

    // 仅当池里还是预期实例时移除并关闭，避免误杀并发新建的客户端
    private void discard(String clientKey, McpClient expected) {
        if (clients.remove(clientKey, expected)) {
            expected.close();
        }
    }

    private static String safe(String name) {
        return name.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
