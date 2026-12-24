package com.pilot.core.mcp;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本地 MCP 子进程 stdio JSON-RPC 2.0 传输层（一行一条消息）
 * <p>
 * 负责跨平台进程启动与环境清洗、有界队列异步写管道、后台帧读取线程、服务端 ping 应答与非阻塞管道回收。
 */
class McpStdioTransport {

    private static final Duration REPLY_WRITE_TIMEOUT = Duration.ofSeconds(20); // 回应服务端主动请求的最大写入时限

    private final String name; // 服务器名
    private final McpServerConfig config; // 启动配置
    private final Path workdir; // 规范化后的工作目录
    private final Path logFile; // stderr 追加日志文件（可为 null）
    private final ObjectMapper mapper; // JSON 序列化器
    private final String extraPath; // 追加到子进程 PATH 前缀的目录
    private final Runnable onToolsListChanged; // 工具清单变更通知回调
    private final Runnable onTerminated; // 传输终止时同步上层客户端状态的回调

    private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>(); // 在途请求映射
    private final Map<CompletableFuture<Void>, Boolean> writes = new ConcurrentHashMap<>(); // 在途写入任务集合
    private final AtomicBoolean closed = new AtomicBoolean(); // 传输关闭标记
    private final AtomicInteger consecutiveReadTimeouts = new AtomicInteger(); // 连续只读元数据超时计数
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(
            1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64), task -> {
                Thread thread = new Thread(task, "pilot-mcp-writer");
                thread.setDaemon(true);
                return thread;
            }); // 单线程有界写管道执行器

    private volatile Process process; // 子进程实例
    private volatile OutputStream stdin; // 子进程标准输入流

    McpStdioTransport(String name, McpServerConfig config, Path workdir, Path logFile, ObjectMapper mapper,
            String extraPath, Runnable onToolsListChanged, Runnable onTerminated) {
        this.name = name;
        this.config = config;
        this.workdir = workdir;
        this.logFile = logFile;
        this.mapper = mapper;
        this.extraPath = extraPath;
        this.onToolsListChanged = onToolsListChanged;
        this.onTerminated = onTerminated;
    }

    // 仅当传输未关闭且底层子进程存活时视为在线
    boolean running() {
        if (closed.get()) {
            return false;
        }
        Process current = process;
        return current != null && current.isAlive();
    }

    ProcessHandle handle() {
        Process current = process;
        return current == null ? null : current.toHandle();
    }

    // 清洗继承环境变量、拼入附加 PATH 与配置 env 后拉起本地子进程，并启动后台读帧线程
    void startProcess() {
        // 先按操作系统补齐可执行命令（Windows 补 .cmd/uvx 路径），再用白名单清洗继承环境防密钥串流
        List<String> command = new ArrayList<>();
        command.add(resolveCommand(config.command()));
        command.addAll(config.args());
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(workdir.toFile());
        builder.environment().clear();
        builder.environment().putAll(EnvironmentSanitizer.defaults().inherit(System.getenv()));
        if (!extraPath.isBlank()) {
            String path = builder.environment().getOrDefault("PATH", "");
            builder.environment().put("PATH", extraPath + File.pathSeparator + path);
        }
        builder.environment().putAll(config.env());
        builder.redirectError(logFile == null ? ProcessBuilder.Redirect.DISCARD
                : ProcessBuilder.Redirect.appendTo(logFile.toFile()));

        // 拉起进程后立刻起守护线程读 stdout；启动失败要立刻关写线程池防止线程泄漏
        try {
            if (logFile != null && logFile.getParent() != null) {
                Files.createDirectories(logFile.getParent());
            }
            Process spawned = builder.start();
            process = spawned;
            stdin = spawned.getOutputStream();
            Thread reader = new Thread(() -> readLoop(spawned), "pilot-mcp-" + name);
            reader.setDaemon(true);
            reader.start();
        } catch (IOException e) {
            writer.shutdownNow();
            throw new McpException("无法启动 MCP 服务器 " + name + "（" + config.command() + "）：" + e.getMessage());
        }
    }

    // 异步转同步发 JSON-RPC 请求：先登记 future 再入队写管道，超时或中断时按方法语义取消或熔断连接
    JsonNode request(long id, String method, Map<String, Object> params, long deadline) {
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        AtomicBoolean dispatched = new AtomicBoolean();
        AtomicBoolean writtenOk = new AtomicBoolean();

        // 先登记谁在等这条回复，再发请求。服务端回得再快，读线程也能按编号找到它。
        pending.put(id, future);
        try {
            Map<String, Object> message = new LinkedHashMap<>();
            message.put("jsonrpc", "2.0");
            message.put("id", id);
            message.put("method", method);
            message.put("params", params);

            // 写请求和等回复共用一个截止时间，发送慢了就少等一会儿。
            write(message, deadline, dispatched).get(McpClient.remaining(deadline), TimeUnit.NANOSECONDS);
            writtenOk.set(true);
            JsonNode reply = future.get(McpClient.remaining(deadline), TimeUnit.NANOSECONDS);
            consecutiveReadTimeouts.set(0);
            JsonNode error = reply.path("error");
            Checks.isTrue(error.isMissingNode() || error.isNull(),
                    () -> new McpException(error.path("message").asString("MCP 服务器返回错误")
                            + (error.has("code") ? "（code " + error.path("code").asInt() + "）" : "")));
            return reply.path("result");
        } catch (TimeoutException e) {
            McpException failure = new McpException("MCP 服务器 " + name + " 调用超时（包含发送与等待响应：" + method + "）");
            if (writtenOk.get()) {
                sendCancelNotification(id, "timeout");
            }
            // 只读查询发出后偶尔等不到回复，可以只取消这一条。连续三次超时、发送卡住或涉及写入，都得断开连接。
            boolean softCancel = writtenOk.get() && isReadOnlyMetadataMethod(method)
                    && consecutiveReadTimeouts.incrementAndGet() < 3;
            if (!softCancel) {
                terminate(failure);
            }
            throw McpClient.outcome(failure, method, dispatched.get());
        } catch (InterruptedException e) {
            McpException failure = new McpException("MCP 调用被中断");
            if (writtenOk.get()) {
                sendCancelNotification(id, "interrupted");
            }
            terminate(failure);
            Thread.currentThread().interrupt();
            throw McpClient.outcome(failure, method, dispatched.get());
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            McpException failure = cause instanceof McpException me ? me
                    : new McpException(cause instanceof TimeoutException ? "MCP 发送超时" : String.valueOf(cause));
            terminate(failure);
            throw McpClient.outcome(failure, method, dispatched.get());
        } finally {
            pending.remove(id);
        }
    }

    // 发送无 id 的单向 JSON-RPC 通知（如 notifications/initialized）
    void sendNotification(String method, long deadline) {
        try {
            write(Map.of("jsonrpc", "2.0", "method", method), deadline, new AtomicBoolean())
                    .get(McpClient.remaining(deadline), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new McpException("MCP 发送被中断");
        } catch (ExecutionException | TimeoutException e) {
            throw new McpException("MCP 发送失败或超时：" + e.getMessage());
        }
    }

    // 幂等终止传输：批量快速失败全部在途请求/写入、停写线程、杀子进程并异步关管道
    void terminate(McpException failure) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        onTerminated.run();
        Process current = process;
        process = null;
        pending.values().forEach(future -> future.completeExceptionally(failure));
        writes.keySet().forEach(future -> future.completeExceptionally(failure));
        writer.shutdownNow();
        if (current == null) return;
        // Process.destroy / OutputStream.close 可能阻塞在写锁上，先经进程句柄终止再后台关闭管道
        ProcessSupport.terminate(current);
        Thread cleanup = new Thread(() -> closeProcessStreams(current), "pilot-mcp-cleanup-" + name);
        cleanup.setDaemon(true);
        cleanup.start();
    }

    private static void closeProcessStreams(Process current) {
        try {
            current.getOutputStream().close();
            current.getInputStream().close();
            current.getErrorStream().close();
        } catch (IOException ignored) {
            // 已终止的管道无需处理
        }
    }

    /**
     * Windows 上 npx/npm/pnpm/yarn 是 .cmd 脚本，uvx 需按 PATH 解析，ProcessBuilder 不会自动补扩展名
     */
    static String resolveCommand(String command, boolean windows, String path) {
        if (!windows) {
            return command;
        }
        String lower = command.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".exe") || lower.endsWith(".cmd") || lower.endsWith(".bat")
                || command.contains("/") || command.contains("\\")) {
            return command;
        }
        if ("uvx".equals(lower)) return resolveUvxCommand(command, path);
        return List.of("npx", "npm", "pnpm", "yarn").contains(lower) ? command + ".cmd" : command;
    }

    // 在 Windows PATH 里查找 uvx 真实可执行文件（兼容 .exe/.cmd），找不到原样返回
    private static String resolveUvxCommand(String command, String path) {
        if (path == null || path.isBlank()) return command;
        return ExecutablePath.executableCandidates(ExecutablePath.directories(path), command, true)
                .filter(Files::isRegularFile)
                .map(Path::toString)
                .findFirst()
                .orElse(command);
    }

    private static String resolveCommand(String command) {
        return resolveCommand(command, HostOs.isWindows(), ExecutablePath.inherited(System.getenv()));
    }

    // 只有资源/提示读取这类无副作用查询允许单次超时软取消，tools/call 绝不软取消
    private static boolean isReadOnlyMetadataMethod(String method) {
        return "resources/list".equals(method) || "resources/read".equals(method)
                || "prompts/list".equals(method) || "prompts/get".equals(method);
    }

    // 请求超时或被中断后补发一条 MCP 规范的 notifications/cancelled，提醒子进程停手
    private void sendCancelNotification(long requestId, String reason) {
        if (!running()) {
            return;
        }
        Map<String, Object> cancel = new LinkedHashMap<>();
        cancel.put("jsonrpc", "2.0");
        cancel.put("method", "notifications/cancelled");
        cancel.put("params", Map.of("requestId", requestId, "reason", reason));
        write(cancel, McpClient.deadline(Duration.ofSeconds(2)), new AtomicBoolean());
    }

    // 序列化、排队、管道写入及 flush 共用同一绝对时限，读取线程绝不阻塞等待写入
    private CompletableFuture<Void> write(Map<String, Object> message, long deadline, AtomicBoolean dispatched) {
        // 先登记在途写入并挂上硬超时，写管道卡死超时直接熔断整个连接
        CompletableFuture<Void> written = new CompletableFuture<>();
        writes.put(written, Boolean.TRUE);
        written.orTimeout(McpClient.remaining(deadline), TimeUnit.NANOSECONDS).whenComplete((ignored, error) -> {
            writes.remove(written);
            if (error instanceof TimeoutException) {
                terminate(new McpException("MCP 发送超时，连接已关闭"));
            }
        });

        // 投递给单线程有界写执行器，队列满或进程已停则立刻让 future 失败
        try {
            Checks.isTrue(running(), () -> new McpException("MCP 服务器 " + name + " 未运行"));
            writer.execute(() -> writeMessageTask(message, deadline, dispatched, written));
        } catch (RejectedExecutionException | McpException e) {
            written.completeExceptionally(new McpException("MCP 写入队列不可用：" + e.getMessage()));
        }
        return written;
    }

    // 在单写线程内序列化、限长校验并把一行 JSON 刷进子进程 stdin
    private void writeMessageTask(Map<String, Object> message, long deadline, AtomicBoolean dispatched,
            CompletableFuture<Void> written) {
        if (written.isDone() || closed.get()) return;
        try {
            byte[] line = (mapper.writeValueAsString(message) + "\n").getBytes(StandardCharsets.UTF_8);
            Checks.isTrue(line.length <= McpJson.MAX_FRAME_BYTES, () -> new McpException("MCP 请求超过大小上限，尚未发送"));
            // 先标记可能已发送再检查关闭，避免关闭方误判未发出而写线程随后继续落管
            dispatched.set(true);
            if (written.isDone() || closed.get() || System.nanoTime() >= deadline) return;
            stdin.write(line);
            stdin.flush();
            written.complete(null);
        } catch (IOException e) {
            McpException failure = new McpException("与 MCP 服务器 " + name + " 通信失败：" + e.getMessage());
            written.completeExceptionally(failure);
            terminate(failure);
        } catch (RuntimeException e) {
            written.completeExceptionally(new McpException("MCP 请求无法发送：" + e.getMessage()));
        }
    }

    // 后台读帧主循环：按行读取子进程 stdout，任一异常或 EOF 均终止传输并唤醒全部等待方
    private void readLoop(Process owner) {
        try (InputStream reader = new BufferedInputStream(owner.getInputStream())) {
            byte[] line;
            while ((line = McpJson.readFrame(reader, McpJson.MAX_FRAME_BYTES)) != null) {
                dispatchFrame(line);
            }
        } catch (IOException | McpException e) {
            terminate(e instanceof McpException me ? me : new McpException("MCP 读取失败：" + e.getMessage()));
        } finally {
            terminate(new McpException("MCP 服务器 " + name + " 已退出或关闭输出"));
        }
    }

    // 分发单条 JSON-RPC 报文：服务端通知、服务端反向请求或匹配 pending 表的响应
    private void dispatchFrame(byte[] line) {
        JsonNode node = McpJson.parse(line);
        if (node == null || node.isMissingNode()) return;
        boolean hasMethod = node.has("method");
        if ("notifications/tools/list_changed".equals(node.path("method").asString("")) && !node.has("id")) {
            onToolsListChanged.run();
            return;
        }
        if (hasMethod && node.has("id")) {
            answerServerRequest(node);
            return;
        }
        if (!hasMethod && node.has("id")) completePendingResponse(node);
    }

    // 校验响应结构合法后完成对应 requestId 的 future，结构损坏直接抛错熔断连接
    private void completePendingResponse(JsonNode node) {
        CompletableFuture<JsonNode> future = pending.get(node.path("id").asLong(-1));
        if (future == null) return;
        boolean valid = "2.0".equals(node.path("jsonrpc").asString(""))
                && node.has("result") != node.has("error")
                && (!node.has("result") || node.path("result").isObject())
                && (!node.has("error") || node.path("error").isObject());
        Checks.isTrue(valid, () -> new McpException("MCP 响应结构无效，不能确认调用结果"));
        future.complete(node);
    }

    // 应答子进程主动发来的请求：ping 正常回空对象，其余方法统一回 -32601 不支持
    private void answerServerRequest(JsonNode request) {
        Map<String, Object> reply = new LinkedHashMap<>();
        reply.put("jsonrpc", "2.0");
        reply.put("id", mapper.convertValue(request.path("id"), Object.class));
        if ("ping".equals(request.path("method").asString(""))) {
            reply.put("result", Map.of());
        } else {
            reply.put("error", Map.of("code", -32601, "message", "Pilot 不支持该方法"));
        }
        write(reply, McpClient.deadline(REPLY_WRITE_TIMEOUT), new AtomicBoolean());
    }
}
