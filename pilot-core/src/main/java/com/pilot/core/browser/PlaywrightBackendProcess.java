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
 * Playwright Node.js sidecar 子进程管理器
 * <p>
 * 负责子进程启停、JSON Lines 请求/响应配对、单会话超时隔离以及空闲自动回收。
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
    private long generation;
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
     * 发送单条 JSON Lines 请求并等待 sidecar 响应，支持单会话超时隔离与重启后镜像重放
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
            synchronized (lifecycle) {
                boolean wasStopped = process == null || !process.isAlive();
                ensureStarted();
                restartedMirror = wasStopped && hasActiveMirrors.getAsBoolean() && !"mirror-start".equals(op)
                        && !"mirror-stop".equals(op) && !"probe".equals(op) && !"ping".equals(op);
                lastUsed = System.currentTimeMillis();
                pending.put(id, future);
                stdin.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                stdin.flush();
            }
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
                // sidecar 事件循环仍健康：仅中止超时会话，保护其他并行会话的页面状态
                closeSessionQuietly(sessionId);
                throw new BrowserException(
                        "浏览器操作超过 " + timeout.toSeconds() + " 秒没有响应，已重置当前会话页面（其他会话不受影响）；请重新 navigate 后再试。");
            }
            // sidecar 本身无响应或全局握手超时：整进程重置，下次调用重新拉起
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

    // 调用方必须持有 lifecycle 锁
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
        builder.redirectError(ProcessBuilder.Redirect.appendTo(home.resolve("sidecar.log").toFile()));
        Process started = builder.start();
        process = started;
        stdin = started.getOutputStream();
        generation++;
        CompletableFuture<JsonNode> handshake = new CompletableFuture<>();
        Thread reader = new Thread(() -> readLoop(started, handshake), "pilot-browser-reader");
        reader.setDaemon(true);
        reader.start();
        startReaper();
        try {
            handshake.get(START_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            ProcessSupport.terminate(started);
            process = null;
            throw new BrowserException("浏览器 sidecar 启动失败：" + (e instanceof TimeoutException ? "握手超时" : e.getMessage()));
        }
    }

    private void mergeEnvironment(ProcessBuilder builder) {
        if (environment.isEmpty()) return;
        Map<String, String> target = builder.environment();
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            putEnvironmentEntry(target, entry.getKey(), entry.getValue());
        }
    }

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

    private void failSidecarReadLoop(Process owner, CompletableFuture<JsonNode> handshake) {
        BrowserException gone = new BrowserException("浏览器进程已退出");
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

    private static boolean sleepReaperInterval(long interval) {
        try {
            Thread.sleep(interval);
            return true;
        } catch (InterruptedException e) {
            return false;
        }
    }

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
