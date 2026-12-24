package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;

import com.pilot.core.util.FileNames;
import com.pilot.kit.util.Checks;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 跨平台 LSP 语言服务器管理器：按 (langKey, projectRoot) 缓存并复用本机语言服务器，
 * 支持异步非阻塞后台预热、连续崩溃熔断冷却与文件变更生命周期广播
 */
@Slf4j
public class LspManager implements AutoCloseable {

    static final long DEFAULT_MISSING_BINARY_COOLDOWN_MS = 10L * 60_000L; // 缺失语言服务器二进制时的默认冷却时长
    static final long DEFAULT_STARTUP_FAILURE_COOLDOWN_MS = 2L * 60_000L; // 启动或握手失败时的默认冷却时长

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10); // 默认请求超时时间
    private static final Duration WARMUP_DIAG_TIMEOUT = Duration.ofSeconds(2); // 预热后初始化诊断同步超时时间
    private static final long RAPID_CRASH_WINDOW_MS = 30_000L; // 判定快速连续崩溃的时间窗口
    private static final int MAX_RAPID_CRASHES = 2; // 触发熔断退避的连续崩溃次数阈值

    /**
     * 语言服务器描述规格（跨包公共契约，供 pilot-server IDE 与导航桥接复用）
     */
    public record ServerSpec(String languageKey, String languageId, List<String> command, String installHint,
        Path projectRoot) {

        public ServerSpec(String languageKey, String languageId, List<String> command, String installHint) {
            this(languageKey, languageId, command, installHint, null);
        }
    }

    @FunctionalInterface
    interface ClientFactory {
        LspClient start(Path projectRoot, ServerSpec spec, Duration timeout) throws IOException;
    }

    @Getter
    private static class CrashState {
        private final long startedAtMs; // 最近一次启动或记录崩溃的时间戳
        private final int consecutiveCrashes; // 连续崩溃累计次数

        private CrashState(long startedAtMs, int consecutiveCrashes) {
            this.startedAtMs = startedAtMs;
            this.consecutiveCrashes = consecutiveCrashes;
        }
    }

    private final Path workspace; // 规范化的工作区根目录
    private final Function<String, List<String>> customCommandResolver; // 测试或自定义命令解析器（可空）
    private final Duration timeout; // 单个 LSP 请求默认超时
    private final ClientFactory clientFactory; // 语言服务器进程启动工厂
    private final LongSupplier clockMillis; // 毫秒时钟来源（便于测试推进冷却期）
    private final long missingBinaryCooldownMs; // 缺失二进制熔断冷却毫秒数
    private final long startupFailureCooldownMs; // 启动失败熔断冷却毫秒数
    private final ConcurrentMap<String, LspClient> clients = new ConcurrentHashMap<>(); // (langKey, projectRoot) 对应存活客户端
    private final ConcurrentMap<String, Object> instanceLocks = new ConcurrentHashMap<>(); // 按实例键隔离的启动同步锁
    private final Set<String> warmingInstances = ConcurrentHashMap.newKeySet(); // 正在后台预热的实例键集合
    private final ConcurrentMap<String, Thread> warmUpThreads = new ConcurrentHashMap<>(); // 活跃预热虚拟线程登记表
    private final ConcurrentMap<String, Long> warmUpBlockedUntilMs = new ConcurrentHashMap<>(); // 实例冷却截止时间戳
    private final ConcurrentMap<String, CrashState> crashStates = new ConcurrentHashMap<>(); // 实例连续崩溃计数状态
    private final AtomicBoolean closed = new AtomicBoolean(false); // 管理器是否已关闭

    public LspManager(Path workspace) {
        this(workspace, null, DEFAULT_TIMEOUT);
    }

    LspManager(Path workspace, Function<String, List<String>> customCommandResolver, Duration timeout) {
        this(workspace, customCommandResolver, timeout, null, System::currentTimeMillis,
            DEFAULT_MISSING_BINARY_COOLDOWN_MS, DEFAULT_STARTUP_FAILURE_COOLDOWN_MS);
    }

    LspManager(Path workspace, Function<String, List<String>> customCommandResolver, Duration timeout,
        ClientFactory clientFactory, LongSupplier clockMillis, long missingBinaryCooldownMs,
        long startupFailureCooldownMs) {
        this.workspace = Checks.isNotNull(workspace, "工作区路径不能为空").toAbsolutePath().normalize();
        this.customCommandResolver = customCommandResolver;
        this.timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        this.clientFactory = clientFactory == null ? (root, spec, reqTimeout) -> LspClient.startProcess(root,
            spec.command(), handshakeTimeoutFor(spec.languageKey(), reqTimeout), reqTimeout) : clientFactory;
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
        this.missingBinaryCooldownMs = Math.max(1_000L, missingBinaryCooldownMs);
        this.startupFailureCooldownMs = Math.max(1_000L, startupFailureCooldownMs);
    }

    static Duration handshakeTimeoutFor(String langKey, Duration requestTimeout) {
        return LspServerDiscovery.handshakeTimeoutFor(langKey, requestTimeout);
    }

    public static String languageIdForExtension(String ext) {
        return LspServerDiscovery.languageIdForExtension(ext);
    }

    public static String languageKeyForExtension(String ext) {
        return LspServerDiscovery.languageKeyForExtension(ext);
    }

    /**
     * 为指定文件探测对应语言服务器规格、所属子工程根目录与启动命令
     */
    public ServerSpec detectForFile(Path file) {
        return LspServerDiscovery.detectForFile(workspace, customCommandResolver, file);
    }

    /**
     * 汇总内置支持语言的当前运行、预热或本机可用状态
     */
    public Map<String, String> statusSummary() {
        // 逐个语言按“已运行 -> 后台预热中 -> 本机有可执行命令 -> 未安装”优先级汇报
        Map<String, String> status = new LinkedHashMap<>();
        for (String lang : LspServerDiscovery.SUPPORTED_LANGUAGES) {
            if (hasAliveClientForLanguage(lang)) {
                status.put(lang, "running");
            } else if (isWarming(lang)) {
                status.put(lang, "warming");
            } else {
                List<String> cmd = customCommandResolver != null ? customCommandResolver.apply(lang)
                    : LspServerDiscovery.resolveServerCommand(workspace, lang, workspace, workspace);
                status.put(lang,
                    (cmd != null && !cmd.isEmpty()) ? "available (" + cmd.getFirst() + ")" : "not installed");
            }
        }
        return status;
    }

    /**
     * 查询文件对应的已热启动客户端；不会触发冷启动
     */
    public LspClient runningClientFor(Path file) {
        if (file == null || file.getFileName() == null) {
            return null;
        }
        String langKey = languageKeyForExtension(FileNames.extension(file));
        if (langKey.isEmpty()) {
            return null;
        }

        // 先精确命中子工程根对应的客户端，没有时再回退匹配挂在工作区根上的客户端
        Path projectRoot = resolveProjectRoot(langKey, file);
        LspClient existing = clients.get(instanceKey(langKey, projectRoot));
        if (existing != null && existing.isAlive()) {
            return existing;
        }
        if (projectRoot.equals(workspace)) return null;
        LspClient rootClient = clients.get(instanceKey(langKey, workspace));
        return (rootClient != null && rootClient.isAlive()) ? rootClient : null;
    }

    /**
     * 返回当前任一存活的语言服务器客户端（供未指定路径的 workspace_symbols 复用）
     */
    public LspClient anyRunningClient() {
        for (LspClient client : clients.values()) {
            if (client.isAlive()) {
                return client;
            }
        }
        return null;
    }

    /**
     * 向已运行的语言服务器同步文件修改或删除生命周期事件
     */
    public void notifyFileChanged(Path file) {
        LspClient client = runningClientFor(file);
        if (client == null) {
            return;
        }

        // 文件已被删走 didClose + FILE_DELETED；文件还在且已打开则先同步内容+didSave，最后都补发文件变更事件
        try {
            if (Files.notExists(file)) {
                notifyFileDeleted(client, file);
                return;
            }
            if (client.isDocumentOpen(file)) {
                client.syncDocument(file, detectForFile(file).languageId());
                client.didSave(file, null);
            }
            client.didChangeWatchedFiles(file, LspClient.FILE_CHANGED);
        } catch (IOException error) {
            log.debug("通知 LSP 文件变更失败 {}: {}", file, error.getMessage());
        }
    }

    private static void notifyFileDeleted(LspClient client, Path file) throws IOException {
        if (client.isDocumentOpen(file)) client.didClose(file);
        client.didChangeWatchedFiles(file, LspClient.FILE_DELETED);
    }

    /**
     * 异步触发后台非阻塞预热；同一实例预热中或处于熔断冷却期时立即去重返回 false
     */
    public boolean warmUpAsync(Path file) {
        if (closed.get() || file == null || file.getFileName() == null) {
            return false;
        }
        String langKey = languageKeyForExtension(FileNames.extension(file));
        if (langKey.isEmpty()) {
            return false;
        }

        // 已存活、冷却中或已在预热队列里直接去重；启动前再复检一次 closed 防止关闭竞态漏掉虚拟线程
        Path target = file.toAbsolutePath().normalize();
        String key = instanceKey(langKey, resolveProjectRoot(langKey, target));
        if (isInstanceWarm(key) || isInstanceCoolingDown(key) || !warmingInstances.add(key)) {
            return false;
        }
        Thread worker = Thread.ofVirtual().name("lsp-warmup-" + langKey).unstarted(() -> runWarmUp(key, target));
        warmUpThreads.put(key, worker);
        if (closed.get()) {
            warmUpThreads.remove(key, worker);
            warmingInstances.remove(key);
            return false;
        }
        worker.start();
        return true;
    }

    boolean isWarming(String langKey) {
        return langKey != null && !langKey.isEmpty()
            && warmingInstances.stream().anyMatch(k -> k.startsWith(langKey + "|"));
    }

    boolean isWarming(Path file) {
        if (file == null || file.getFileName() == null) {
            return false;
        }
        String langKey = languageKeyForExtension(FileNames.extension(file));
        return !langKey.isEmpty() && warmingInstances.contains(instanceKey(langKey, resolveProjectRoot(langKey, file)));
    }

    boolean isWarmUpCoolingDown(String langKey) {
        return langKey != null && !langKey.isEmpty() && warmUpBlockedUntilMs.keySet().stream()
            .anyMatch(k -> k.startsWith(langKey + "|") && isInstanceCoolingDown(k));
    }

    /**
     * 获取或按需冷启动指定规格的语言服务器客户端；连续秒崩时触发熔断拒绝重复拉起
     */
    public LspClient clientFor(ServerSpec spec) throws IOException {
        Checks.isTrue(!closed.get(), () -> new IOException("LspManager 已关闭"));
        Checks.isTrue(spec != null && !spec.command().isEmpty(),
            () -> new IOException(spec == null ? "未知语言服务器" : spec.installHint()));
        Path projectRoot = spec.projectRoot() == null ? workspace : spec.projectRoot().toAbsolutePath().normalize();
        String key = instanceKey(spec.languageKey(), projectRoot);
        Object lock = instanceLocks.computeIfAbsent(key, ignored -> new Object());
        synchronized (lock) {
            Checks.isTrue(!closed.get(), () -> new IOException("LspManager 已关闭"));

            // 1. 复用存活客户端；发现已退出实例则清理并登记崩溃状态
            LspClient existing = clients.get(key);
            if (existing != null && existing.isAlive()) {
                return existing;
            }
            if (existing != null) {
                clients.remove(key, existing);
                existing.close();
                recordCrash(key, true);
            }
            if (isInstanceCoolingDown(key)) {
                throw new IOException("LSP 服务器连续崩溃已触发熔断冷却（" + spec.languageKey() + "）");
            }

            // 2. 启动新实例并在关闭竞态下即时回收
            try {
                LspClient started = clientFactory.start(projectRoot, spec, timeout);
                if (closed.get()) {
                    started.close();
                    throw new IOException("LspManager 已关闭");
                }
                clients.put(key, started);
                warmUpBlockedUntilMs.remove(key);
                CrashState prev = crashStates.get(key);
                crashStates.put(key,
                    new CrashState(clockMillis.getAsLong(), prev == null ? 0 : prev.getConsecutiveCrashes()));
                return started;
            } catch (IOException | RuntimeException failure) {
                recordCrash(key, false);
                throw failure;
            }
        }
    }

    void registerClientForTest(String languageKey, LspClient client) {
        clients.put(instanceKey(languageKey, workspace), client);
    }

    Path resolveProjectRoot(String langKey, Path file) {
        return LspServerDiscovery.resolveProjectRoot(workspace, langKey, file);
    }

    static List<String> buildJdtlsCommand(Path projectRoot, Path jdtlsBinary) {
        return LspServerDiscovery.buildJdtlsCommand(projectRoot, jdtlsBinary);
    }

    static List<String> buildJdtlsCommand(Path projectRoot, Path jdtlsBinary, Path lombokJar) {
        return LspServerDiscovery.buildJdtlsCommand(projectRoot, jdtlsBinary, lombokJar);
    }

    static Path findLombokJar(Path projectRoot, Path m2Repo, Path gradleCache) {
        return LspServerDiscovery.findLombokJar(projectRoot, m2Repo, gradleCache);
    }

    /** 关闭管理器：先标 closed、打断所有预热虚拟线程，再逐个关闭存活的语言服务器 */
    @Override
    public void close() {
        closed.set(true);
        warmUpThreads.values().forEach(Thread::interrupt);
        warmUpThreads.clear();
        List<LspClient> toClose = new ArrayList<>(clients.values());
        clients.clear();
        toClose.forEach(LspClient::close);
    }

    /** 判断实例是否仍在冷却窗口内，冷却到期后顺手重置崩溃计数 */
    private boolean isInstanceCoolingDown(String key) {
        Long until = warmUpBlockedUntilMs.get(key);
        if (until == null) {
            return false;
        }
        if (clockMillis.getAsLong() < until) {
            return true;
        }
        warmUpBlockedUntilMs.remove(key, until);
        crashStates.remove(key);
        return false;
    }

    private boolean isInstanceWarm(String key) {
        LspClient existing = clients.get(key);
        return existing != null && existing.isAlive();
    }

    private boolean hasAliveClientForLanguage(String langKey) {
        return clients.entrySet().stream()
            .anyMatch(e -> e.getKey().startsWith(langKey + "|") && e.getValue().isAlive());
    }

    /** 后台预热线程体：探测命令、拉起 LSP 并顺带拉一次初始诊断；缺二进制或启动失败自动挂熔断冷却 */
    private void runWarmUp(String key, Path file) {
        try {
            if (closed.get() || isInstanceWarm(key)) {
                return;
            }
            // 本机没装对应语言服务器时挂 10 分钟长冷却，避免每次编辑都重复探测
            ServerSpec spec = detectForFile(file);
            if (spec.command().isEmpty()) {
                warmUpBlockedUntilMs.put(key, clockMillis.getAsLong() + missingBinaryCooldownMs);
                return;
            }
            if (closed.get()) {
                return;
            }
            LspClient started = clientFor(spec);
            syncWarmUpDiagnostics(started, file, spec.languageId());
        } catch (IOException | RuntimeException failure) {
            if (!closed.get()) {
                warmUpBlockedUntilMs.putIfAbsent(key, clockMillis.getAsLong() + startupFailureCooldownMs);
                log.debug("LSP 后台预热失败 [{}]: {}", key, failure.getMessage());
            }
        } finally {
            // 无论成功或失败都要摘除预热占位，并在管理器刚好关闭时清理可能刚启动的残留实例
            warmUpThreads.remove(key, Thread.currentThread());
            warmingInstances.remove(key);
            cleanupLeakedClientIfClosed(key);
        }
    }

    /** 预热成功后趁热打开触发文件并同步一次诊断，让后续写盘能直接命中暖缓存 */
    private void syncWarmUpDiagnostics(LspClient started, Path file, String languageId) {
        if (started == null || !started.isAlive() || closed.get() || !Files.isRegularFile(file)
            || languageId.isEmpty()) {
            return;
        }
        try {
            started.diagnostics(file, languageId, WARMUP_DIAG_TIMEOUT);
        } catch (IOException | RuntimeException syncError) {
            log.debug("LSP 后台预热初始化诊断同步失败 {}: {}", file, syncError.getMessage());
        }
    }

    private void cleanupLeakedClientIfClosed(String key) {
        if (!closed.get()) return;
        LspClient leaked = clients.remove(key);
        if (leaked != null) leaked.close();
    }

    /** 记录实例崩溃并在 30 秒内连续秒崩达到阈值时触发指数退避熔断 */
    private void recordCrash(String key, boolean requireRapidWindow) {
        long now = clockMillis.getAsLong();
        CrashState prev = crashStates.get(key);
        if (requireRapidWindow && (prev == null || now - prev.getStartedAtMs() >= RAPID_CRASH_WINDOW_MS)) {
            crashStates.remove(key);
            return;
        }
        int crashes = prev == null ? 1 : prev.getConsecutiveCrashes() + 1;
        crashStates.put(key, new CrashState(now, crashes));
        if (crashes >= MAX_RAPID_CRASHES) {
            warmUpBlockedUntilMs.put(key,
                now + startupFailureCooldownMs * (1L << Math.min(crashes - MAX_RAPID_CRASHES, 3)));
        }
    }

    private String instanceKey(String langKey, Path projectRoot) {
        return LspServerDiscovery.instanceKey(workspace, langKey, projectRoot);
    }
}
