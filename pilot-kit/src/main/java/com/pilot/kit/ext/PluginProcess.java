package com.pilot.kit.ext;

import com.pilot.kit.util.Checks;
import com.pilot.kit.wire.RpcError;
import com.pilot.kit.wire.RpcRequest;
import com.pilot.kit.wire.RpcResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 插件子进程的 stdio 通信管线：按“一行一条 UTF-8 JSON”收发 JSON-RPC 2.0，
 * 顺带负责单帧限长、超时取消、收集 stderr 排障日志以及进程崩溃时快速失败
 */
public class PluginProcess implements AutoCloseable {

    private static final int MAX_LINE_CHARS = 4 * 1024 * 1024; // 单行响应最多 4M 字符，防异常插件撑爆内存
    private static final int MAX_STDERR_LINES = 20; // 最多保留最近 20 行 stderr，报错时附带出去方便排查

    private final String pluginId; // 所属插件标识
    private final ObjectMapper mapper; // JSON 编解码器
    private final Process process; // 底层子进程句柄
    private final BufferedWriter stdin; // 写向插件标准输入的缓冲流
    private final AtomicLong seq = new AtomicLong(1); // 递增生成每个 RPC 请求的唯一 id
    private final Map<String, CompletableFuture<RpcResponse>> pending = new ConcurrentHashMap<>(); // 在途请求表（key 为请求 id）
    private final Deque<String> stderrTail = new ArrayDeque<>(); // 环形保存最近几行 stderr，用自身对象锁同步
    private final Object writeLock = new Object(); // 串行化写入 stdin 的锁，防止多线程把 JSON 行写串
    private volatile boolean closed; // 是否已主动关闭，用于幂等防重入

    /**
     * 绑定已启动的子进程，并拉起两条虚拟线程分别持续读 stdout（收响应）和 stderr（攒排障日志）
     */
    private PluginProcess(String pluginId, ObjectMapper mapper, Process process) {
        this.pluginId = pluginId;
        this.mapper = mapper;
        this.process = process;
        this.stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        Thread.ofVirtual().name("plugin-stdout-" + pluginId).start(this::readStdoutLoop);
        Thread.ofVirtual().name("plugin-stderr-" + pluginId).start(this::readStderrLoop);
    }

    /**
     * 直接以参数数组（不经过 shell）启动插件子进程
     */
    public static PluginProcess start(PluginManifest manifest, Path workdir, ObjectMapper mapper) throws IOException {
        return start(manifest, workdir, mapper, null);
    }

    /**
     * 启动插件子进程；传入脱敏宿主环境时会先清空默认继承的环境变量再叠加插件配置
     */
    public static PluginProcess start(PluginManifest manifest, Path workdir, ObjectMapper mapper,
                                      Map<String, String> sanitizedHostEnv) throws IOException {
        // 直接把命令数组交给操作系统启动，不经过 shell，避免参数里的空格或引号被误解析
        ProcessBuilder pb = new ProcessBuilder(manifest.getCommand());
        if (workdir != null) pb.directory(workdir.toFile());

        // 如宿主给了脱敏环境变量就整体替换，再叠加插件自己的 env 和 PILOT_PLUGIN_ID
        Map<String, String> env = pb.environment();
        replaceHostEnv(env, sanitizedHostEnv);
        env.putAll(manifest.getEnv());
        env.put("PILOT_PLUGIN_ID", manifest.getId());

        Process proc = pb.start();
        return new PluginProcess(manifest.getId(), mapper, proc);
    }

    /**
     * 用脱敏后的宿主环境变量整体替换默认继承环境，避免把宿主敏感变量漏给插件
     */
    private static void replaceHostEnv(Map<String, String> env, Map<String, String> sanitizedHostEnv) {
        if (sanitizedHostEnv == null) return;
        env.clear();
        env.putAll(sanitizedHostEnv);
    }

    public boolean isAlive() {
        return !closed && process.isAlive();
    }

    /**
     * 发送一条 JSON-RPC 请求并阻塞等到响应或超时；超时、中断或写入失败都会清理在途记录并抛异常
     */
    public RpcResponse call(String method, Map<String, Object> params, Duration timeout) {
        // 进程已经关了或提前挂了就直接拦截，把最近 stderr 带出去方便排查
        Checks.isTrue(!closed && process.isAlive(),
                () -> new IllegalStateException("插件 " + pluginId + " 进程未运行" + stderrSummary()));

        // 顺序不能乱：先把 future 挂进 pending 表再发请求，防止响应回得太快导致读线程找不到等待方
        String requestId = String.valueOf(seq.getAndIncrement());
        CompletableFuture<RpcResponse> future = new CompletableFuture<>();
        pending.put(requestId, future);

        try {
            // 序列化成单行 JSON 写入 stdin，再按指定超时（至少 1ms）等读线程回填结果
            RpcRequest request = RpcRequest.call(requestId, method, params == null ? Map.of() : params);
            writeJsonLine(mapper.writeValueAsString(request));
            return future.get(Math.max(1L, timeout.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            // 任何异常出口都要顺手删掉 pending 里的记录，避免超时请求长期残留占内存
            pending.remove(requestId);
            throw new IllegalStateException(
                    "插件 " + pluginId + " 调用 " + method + " 超时（" + timeout.toMillis() + "ms）", e);
        } catch (InterruptedException e) {
            pending.remove(requestId);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("插件 " + pluginId + " 调用被中断", e);
        } catch (ExecutionException e) {
            pending.remove(requestId);
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IllegalStateException("插件 " + pluginId + " 调用失败：" + cause.getMessage(), cause);
        } catch (IOException e) {
            pending.remove(requestId);
            throw new IllegalStateException(
                    "向插件 " + pluginId + " 写入请求失败：" + e.getMessage() + stderrSummary(), e);
        }
    }

    /**
     * 加锁往插件 stdin 写一行完整 JSON 并立即 flush，防止并发调用把两帧写串
     */
    private void writeJsonLine(String line) throws IOException {
        synchronized (writeLock) {
            stdin.write(line);
            stdin.newLine();
            stdin.flush();
        }
    }

    /**
     * stdout 后台读线程主循环：持续消费插件回包，一旦流断开或读异常就把所有在途请求统一快速失败
     */
    private void readStdoutLoop() {
        try (BufferedReader reader =
                     new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            drainStdout(reader);
        } catch (IOException e) {
            failAllPending("插件 " + pluginId + " 输出读取异常：" + e.getMessage());
            return;
        }
        // 流正常读到 EOF 说明插件进程已退出，唤醒所有还在傻等的调用方
        failAllPending("插件 " + pluginId + " 进程已退出" + stderrSummary());
    }

    /**
     * 逐行读取 stdout，跳过空行后交给 dispatchLine 按请求 id 分发
     */
    private void drainStdout(BufferedReader reader) throws IOException {
        String line;
        while ((line = readBoundedLine(reader)) != null) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) continue;
            dispatchLine(trimmed);
        }
    }

    /**
     * 按字符读出下一行文本，超过 MAX_LINE_CHARS 立即报错停读，防止单行超大输出撑爆内存
     */
    private String readBoundedLine(BufferedReader reader) throws IOException {
        StringBuilder sb = new StringBuilder();
        int ch;
        while ((ch = reader.read()) != -1) {
            // 兼容 Windows 的 \r\n，遇到 \r 跳过，遇到 \n 结束当前行
            if (ch == '\n') return sb.toString();
            if (ch == '\r') continue;
            Checks.isTrue(sb.length() < MAX_LINE_CHARS,
                    () -> new IOException("单帧超过 " + MAX_LINE_CHARS + " 字符上限"));
            sb.append((char) ch);
        }
        // 什么都没读到就遇到 EOF 返回 null，读了一半才到 EOF 则把剩余内容返回出去
        return sb.isEmpty() ? null : sb.toString();
    }

    /**
     * 解析插件返回的一行 JSON，按 id 取出对应的在途 future 并回填结果
     */
    private void dispatchLine(String line) {
        // 插件有时会在 stdout 混打印普通日志，解析不了 JSON 直接忽略，别把整个连接断开
        JsonNode root;
        try {
            root = mapper.readTree(line);
        } catch (RuntimeException ignored) {
            return;
        }

        // 没带 id 的属于单向通知或无关输出，不需要唤醒任何调用方
        if (root == null || !root.isObject() || !root.has("id") || root.get("id").isNull()) {
            return;
        }

        // 按 id 从 pending 表取走等待方；取不到说明调用方已经超时放弃了
        String id = root.get("id").isString() ? root.get("id").asString() : root.get("id").toString();
        CompletableFuture<RpcResponse> future = pending.remove(id);
        if (future == null) return;

        future.complete(buildResponse(id, root));
    }

    /**
     * 把 JSON 节点转成 RpcResponse：带 error 对象走失败分支，否则把 result 转成通用对象
     */
    private RpcResponse buildResponse(String id, JsonNode root) {
        JsonNode errNode = root.get("error");
        if (errNode != null && errNode.isObject()) return RpcResponse.fail(id, parseRpcError(errNode));

        Object result = root.has("result") ? mapper.convertValue(root.get("result"), Object.class) : Map.of();
        return RpcResponse.ok(id, result);
    }

    /**
     * 从 JSON-RPC error 节点里提取错误码、文案和附加 data，缺失字段用默认内部错误兜底
     */
    private static RpcError parseRpcError(JsonNode errNode) {
        return new RpcError(
                errNode.path("code").asInt(RpcError.INTERNAL_ERROR),
                errNode.path("message").asString("插件返回错误"),
                errNode.get("data"));
    }

    /**
     * 后台持续排空插件 stderr，既防止管道缓冲区写满卡死子进程，又保留最近几行方便排障
     */
    private void readStderrLoop() {
        try (BufferedReader reader =
                     new BufferedReader(new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
            drainStderr(reader);
        } catch (IOException ignored) {
            // 进程关闭后 stderr 流自然结束
        }
    }

    private void drainStderr(BufferedReader reader) throws IOException {
        String line;
        while ((line = reader.readLine()) != null) {
            recordStderrLine(line);
        }
    }

    /**
     * 往环形队列里追加一行 stderr，满了就顶掉最早的一行
     */
    private void recordStderrLine(String line) {
        synchronized (stderrTail) {
            if (stderrTail.size() >= MAX_STDERR_LINES) stderrTail.pollFirst();
            stderrTail.addLast(line);
        }
    }

    /**
     * 插件崩溃或卸载时，把所有还在等待响应的调用方一次性唤醒报错，避免无限期挂起
     */
    private void failAllPending(String reason) {
        IllegalStateException failure = new IllegalStateException(reason);
        for (Map.Entry<String, CompletableFuture<RpcResponse>> entry : pending.entrySet()) {
            if (!pending.remove(entry.getKey(), entry.getValue())) continue;
            entry.getValue().completeExceptionally(failure);
        }
    }

    /**
     * 把最近攒下来的 stderr 拼成一段诊断尾巴，挂在异常文案后面方便定位崩溃原因
     */
    private String stderrSummary() {
        synchronized (stderrTail) {
            if (stderrTail.isEmpty()) return "";
            return "（stderr: " + String.join(" | ", stderrTail) + "）";
        }
    }

    /**
     * 幂等关闭插件进程：先发礼貌关机通知，再清掉整棵进程树，最后让所有在途请求立刻失败
     */
    @Override
    public void close() {
        if (closed) return;
        closed = true;

        sendShutdownNoticeQuietly();
        terminateProcessTree();
        failAllPending("插件 " + pluginId + " 已卸载");
    }

    /**
     * 给插件发一条不求回音的 plugin.shutdown 通知并关闭 stdin，让它有机会自己优雅收尾
     */
    private void sendShutdownNoticeQuietly() {
        try {
            Map<String, Object> notify = new LinkedHashMap<>();
            notify.put("jsonrpc", RpcRequest.VERSION);
            notify.put("method", "plugin.shutdown");
            synchronized (writeLock) {
                stdin.write(mapper.writeValueAsString(notify));
                stdin.newLine();
                stdin.flush();
                stdin.close();
            }
        } catch (IOException ignored) {
            // 子进程可能已提前退出
        }
    }

    /**
     * 两段式清理进程树：先等 500ms 自然退出 -> 普通结束子孙进程 -> 再等 500ms 还不退就强杀，防孤儿进程残留
     */
    private void terminateProcessTree() {
        try {
            // 第一阶段：给插件 500ms 响应刚才的 shutdown 通知自行退出
            if (process.waitFor(500, TimeUnit.MILLISECONDS)) return;
            process.descendants().forEach(ProcessHandle::destroy);
            process.destroy();

            // 第二阶段：再宽限 500ms，还不退就直接强杀整棵进程树
            if (process.waitFor(500, TimeUnit.MILLISECONDS)) return;
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }
}
