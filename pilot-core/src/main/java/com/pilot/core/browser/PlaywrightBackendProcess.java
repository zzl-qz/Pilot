package com.pilot.core.browser;

import com.pilot.core.browser.BrowserBackend.BrowserException;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 多个浏览器会话共用一个 Node 进程。每行发一个请求，回来的顺序不一定一样，靠 id 找到等结果的人。
 */
@Slf4j
class PlaywrightBackendProcess {

    static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5); // 关页面尽力而为的超时上限
    private static final Duration START_TIMEOUT = Duration.ofSeconds(15); // 子进程握手超时
    private static final Duration PING_TIMEOUT = Duration.ofSeconds(3); // 单会话超时后探测共享 sidecar 存活的心跳上限

    private final Path node;
    private final Path script;
    private final Path home;
    private final ObjectMapper mapper;
    private final long idleShutdownMs;
    private final Map<String, String> environment; // 合并进 sidecar 进程环境的变量
    private final Consumer<JsonNode> eventHandler;
    private final BooleanSupplier hasActiveMirrors;
    private final Consumer<String> mirrorReplayer;

    private final Object lifecycle = new Object();
    private final AtomicLong ids = new AtomicLong(1);
    private final Map<Long, CompletableFuture<JsonNode>> pending = new ConcurrentHashMap<>();

    private Process process;
    private OutputStream stdin;
    private long generation; // 每次新起进程就加一，便于提醒老会话重新打开页面
    private volatile long lastUsed = System.currentTimeMillis();
    private volatile Thread reaper;
    private volatile boolean closed;

    PlaywrightBackendProcess(Path node, Path script, Path home, ObjectMapper mapper, long idleShutdownMs,
            Map<String, String> environment, Consumer<JsonNode> eventHandler, BooleanSupplier hasActiveMirrors,
            Consumer<String> mirrorReplayer) {
        this.node = node;
        this.script = script;
        this.home = home;
        this.mapper = mapper;
        this.idleShutdownMs = idleShutdownMs;
        this.environment = Copies.map(environment);
        this.eventHandler = eventHandler;
        this.hasActiveMirrors = hasActiveMirrors;
        this.mirrorReplayer = mirrorReplayer;
    }

    boolean isAlive() {
        synchronized (lifecycle) {
            return process != null && process.isAlive();
        }
    }

    long currentGeneration() {
        synchronized (lifecycle) {
            return generation;
        }
    }

    JsonNode request(String sessionId, String op, Map<String, Object> arguments, Duration timeout) {
        return request(sessionId, op, arguments, timeout, true);
    }

    /**
     * 一个页面卡住时先问问进程还在不在。它还能回消息，就尽量只关出问题的会话。
     */
    JsonNode request(String sessionId, String op, Map<String, Object> arguments, Duration timeout,
            boolean isolateTimeout) {
        long id = ids.getAndIncrement();
        CompletableFuture<JsonNode> future = new CompletableFuture<>();
        try {
            Map<String, Object> message = new HashMap<>(arguments);
            message.put("id", id);
            message.put("op", op);
            if (sessionId != null) {
                message.put("session", sessionId);
            }
            String line = mapper.writeValueAsString(message);
            boolean restartedMirror;
            // 启动进程和整行写入共用一把锁，防止两个会话的 JSON 混在同一行
            synchronized (lifecycle) {
                boolean wasStopped = process == null || !process.isAlive();
                ensureStarted();
                restartedMirror = wasStopped && hasActiveMirrors.getAsBoolean() && !"mirror-start".equals(op)
                        && !"mirror-stop".equals(op) && !"probe".equals(op) && !"ping".equals(op);
                lastUsed = System.currentTimeMillis();
                // 先登记再发送，避免读线程收到回信时还找不到这个 id
                pending.put(id, future);
                stdin.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            }

            // 重新订阅画面也要发请求，放到锁外做。等操作结果时其他会话也可以继续写
            if (restartedMirror) {
                String skip = "mirror-start".equals(op) ? sessionId : null;
                CompletableFuture.runAsync(() -> mirrorReplayer.accept(skip));
            }
            JsonNode reply = future.get(Math.max(1, timeout.toMillis()), TimeUnit.MILLISECONDS);
            Checks.isTrue(reply.path("ok").asBoolean(false),
                    () -> new BrowserException(reply.path("error").asString("浏览器操作失败")));
            return reply;
        } catch (TimeoutException e) {
            pending.remove(id);
            if (isolateTimeout && sessionId != null && !"ping".equals(op) && !"probe".equals(op) && !"close".equals(op)
                    && isSidecarHealthy()) {
                // 能收到心跳，先尝试只关这次超时的页面，保留别的会话已经打开的网页
                closeSessionQuietly(sessionId);
                throw new BrowserException(
                        "浏览器操作超过 " + timeout.toSeconds() + " 秒没有响应，已重置当前会话页面（其他会话不受影响）；请重新 navigate 后再试。");
            }
            // 连心跳、握手或关闭请求都等不到回应时，下次调用要重新启动整个进程
            stopProcess();
            throw new BrowserException("浏览器操作超过 " + timeout.toSeconds() + " 秒没有响应，已重置浏览器；页面状态已丢失，请重新 navigate 后再试。");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrowserException("浏览器操作被中断");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw cause instanceof BrowserException be ? be : new BrowserException(String.valueOf(cause));
        } catch (IOException e) {
            stopProcess();
            throw new BrowserException("无法与浏览器进程通信：" + e.getMessage());
        } finally {
            pending.remove(id);
        }
    }

    void stopProcess() {
        synchronized (lifecycle) {
            destroyLocked();
        }
    }

    void close() {
        closed = true;
        stopProcess();
    }

    // 这里本来就在处理超时，ping 再超时就别递归发下一次 ping 了
    private boolean isSidecarHealthy() {
        if (!isAlive()) {
            return false;
        }
        try {
            request(null, "ping", Map.of(), PING_TIMEOUT, false);
            return true;
        } catch (BrowserException ignored) {
            return false;
        }
    }

    private void closeSessionQuietly(String sessionId) {
        try {
            request(sessionId, "close", Map.of(), CLOSE_TIMEOUT, false);
        } catch (BrowserException ignored) {
            // 会话关闭失败不覆盖原始超时错误
        }
    }

    // 调用方持有 lifecycle 锁，第一个请求负责启动并等握手，其余请求复用同一个进程
    private void ensureStarted() throws IOException {
        Checks.isTrue(!closed, () -> new BrowserException("浏览器运行时已关闭"));
        if (process != null && process.isAlive()) {
            return;
        }
        Checks.isTrue(Files.isRegularFile(node),
                () -> new BrowserException("找不到 Node.js（" + node + "），无法启动浏览器 sidecar。"));
        Checks.isTrue(Files.isRegularFile(script), () -> new BrowserException("浏览器 sidecar 脚本缺失：" + script));
        Files.createDirectories(home);
        ProcessBuilder builder = new ProcessBuilder(node.toString(), script.toString());
        builder.directory(home.toFile());
        mergeEnvironment(builder);
        // 标准输出每行都要当成浏览器消息来读，错误日志单独写文件
        builder.redirectError(ProcessBuilder.Redirect.appendTo(home.resolve("sidecar.log").toFile()));
        Process started = builder.start();
        process = started;
        stdin = started.getOutputStream();
        generation++;

        // start() 成功只说明进程起来了，等读线程收到 id 为 0 的消息才能发第一条指令
        CompletableFuture<JsonNode> handshake = new CompletableFuture<>();
        Thread reader = new Thread(() -> readLoop(started, handshake), "pilot-browser-reader");
        reader.setDaemon(true);
        reader.start();
        startReaper();
        try {
            handshake.get(START_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            ProcessSupport.terminate(started);
            process = null;
            String reason = e instanceof TimeoutException ? "握手超时"
                    : (e instanceof InterruptedException ? "握手被中断" : e.getMessage());
            throw new BrowserException("浏览器 sidecar 启动失败：" + reason);
        }
    }

    private void mergeEnvironment(ProcessBuilder builder) {
        if (environment.isEmpty()) return;
        Map<String, String> target = builder.environment();
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            putEnvironmentEntry(target, entry.getKey(), entry.getValue());
        }
    }

    // 优先从随程序提供的目录找 Node 模块，同时保留用户已有的搜索路径。分隔符跟着系统走
    private static void putEnvironmentEntry(Map<String, String> target, String key, String value) {
        if (!"NODE_PATH".equals(key)) {
            target.put(key, value);
            return;
        }
        String existing = target.get("NODE_PATH");
        if (existing != null && !existing.isBlank() && value != null && !value.isBlank()) {
            target.put("NODE_PATH", value + File.pathSeparator + existing);
            return;
        }
        target.put(key, value);
    }

    private void readLoop(Process owner, CompletableFuture<JsonNode> handshake) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(owner.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                handleSidecarLine(line, handshake);
            }
        } catch (IOException ignored) {
            // 进程退出会关闭管道
        } finally {
            failSidecarReadLoop(owner, handshake);
        }
    }

    private void handleSidecarLine(String line, CompletableFuture<JsonNode> handshake) {
        if (line.isBlank()) return;
        JsonNode node;
        try {
            node = mapper.readTree(line);
        } catch (RuntimeException e) {
            return;
        }
        // 主动事件（无 id）走事件通道，其余为请求-响应配对
        if (node.has("event")) {
            eventHandler.accept(node);
            return;
        }
        long id = node.path("id").asLong(-1);
        if (id == 0) {
            handshake.complete(node);
            return;
        }
        CompletableFuture<JsonNode> future = pending.get(id);
        if (future != null) future.complete(node);
    }

    // 旧进程的读线程可能比新进程退出得晚，不能顺手把新请求也标成失败
    private void failSidecarReadLoop(Process owner, CompletableFuture<JsonNode> handshake) {
        BrowserException gone = new BrowserException("浏览器进程已退出");
        // 启动方还拿着锁等握手，所以一定要先叫醒它，再进锁清理
        handshake.completeExceptionally(gone);
        synchronized (lifecycle) {
            if (process == owner) {
                process = null;
                pending.values().forEach(future -> future.completeExceptionally(gone));
            }
        }
    }

    private void startReaper() {
        if (reaper != null || idleShutdownMs <= 0) return;
        Thread thread = new Thread(this::reaperLoop, "pilot-browser-reaper");
        thread.setDaemon(true);
        reaper = thread;
        thread.start();
    }

    private void reaperLoop() {
        long interval = Math.max(50, Math.min(30_000, idleShutdownMs / 2));
        while (!closed) {
            if (!sleepReaperInterval(interval)) return;
            // 面板正在镜像订阅中就不算空闲，避免把用户正在看的浏览器回收掉
            if (hasActiveMirrors.getAsBoolean()) {
                lastUsed = System.currentTimeMillis();
                continue;
            }
            if (System.currentTimeMillis() - lastUsed <= idleShutdownMs || !pending.isEmpty()) continue;
            shutdownIfIdle();
        }
    }

    static boolean sleepReaperInterval(long interval) {
        try {
            Thread.sleep(interval);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // 从上次判断空闲到拿到锁之间可能刚好来了请求，要再查一次最后使用时间
    private void shutdownIfIdle() {
        synchronized (lifecycle) {
            if (process == null || System.currentTimeMillis() - lastUsed <= idleShutdownMs) return;
            log.info("浏览器空闲超过 {} 秒，关闭 sidecar 释放内存", idleShutdownMs / 1000);
            destroyLocked();
        }
    }

    private void destroyLocked() {
        Process current = process;
        process = null;
        if (current == null) {
            return;
        }
        BrowserException gone = new BrowserException("浏览器已关闭");
        pending.values().forEach(future -> future.completeExceptionally(gone));
        try {
            stdin.close();
        } catch (IOException ignored) {
            // 管道已关闭
        }
        // 先让 sidecar 自己收尾关闭 Chromium（stdin 关闭即退出），超时再强杀
        try {
            if (!current.waitFor(3, TimeUnit.SECONDS)) {
                ProcessSupport.terminate(current);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ProcessSupport.terminate(current);
        }
    }
}
