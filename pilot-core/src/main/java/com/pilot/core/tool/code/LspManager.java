package com.pilot.core.tool.code;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.exec.BuildToolEnvironment;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.util.FileNames;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.PilotTemp;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;

/**
 * 跨平台 LSP 语言服务器管理器：按 (langKey, projectRoot) 发现并复用本机语言服务器，
 * 区分冷启动握手超时与请求超时，支持连续崩溃熔断退避与 Java Lombok {@code -javaagent} 自动注入。
 */
public final class LspManager implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger(LspManager.class);
    private static final boolean WINDOWS = HostOs.isWindows();
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration JAVA_HANDSHAKE_TIMEOUT = Duration.ofSeconds(45);
    private static final Duration RUST_HANDSHAKE_TIMEOUT = Duration.ofSeconds(35);
    private static final Duration DEFAULT_HANDSHAKE_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration WARMUP_DIAG_TIMEOUT = Duration.ofSeconds(2);
    private static final long RAPID_CRASH_WINDOW_MS = 30_000L;
    private static final int MAX_RAPID_CRASHES = 2;
    private static final long MAX_MANIFEST_BYTES = 256L * 1024;
    static final long DEFAULT_MISSING_BINARY_COOLDOWN_MS = 10L * 60_000L;
    static final long DEFAULT_STARTUP_FAILURE_COOLDOWN_MS = 2L * 60_000L;

    public record ServerSpec(String languageKey, String languageId, List<String> command, String installHint,
        Path projectRoot) {
        public ServerSpec(String languageKey, String languageId, List<String> command, String installHint) {
            this(languageKey, languageId, command, installHint, null);
        }
    }

    private record CrashState(long startedAtMs, int consecutiveCrashes) {
    }

    @FunctionalInterface
    interface ClientFactory {
        LspClient start(Path projectRoot, ServerSpec spec, Duration timeout) throws IOException;
    }

    private final Path workspace;
    private final Function<String, List<String>> customCommandResolver;
    private final Duration timeout;
    private final ClientFactory clientFactory;
    private final LongSupplier clockMillis;
    private final long missingBinaryCooldownMs;
    private final long startupFailureCooldownMs;
    private final ConcurrentMap<String, LspClient> clients = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Object> instanceLocks = new ConcurrentHashMap<>();
    private final Set<String> warmingInstances = ConcurrentHashMap.newKeySet();
    private final ConcurrentMap<String, Thread> warmUpThreads = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> warmUpBlockedUntilMs = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CrashState> crashStates = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean(false);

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
        this.workspace = Objects.requireNonNull(workspace, "workspace must not be null").toAbsolutePath().normalize();
        this.customCommandResolver = customCommandResolver;
        this.timeout = timeout == null ? DEFAULT_TIMEOUT : timeout;
        this.clientFactory = clientFactory == null ? (root, spec, reqTimeout) -> LspClient.startProcess(root,
            spec.command(), handshakeTimeoutFor(spec.languageKey(), reqTimeout), reqTimeout) : clientFactory;
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
        this.missingBinaryCooldownMs = Math.max(1_000L, missingBinaryCooldownMs);
        this.startupFailureCooldownMs = Math.max(1_000L, startupFailureCooldownMs);
    }

    /** 区分冷启动握手超时（jdtls 45s、rust-analyzer 35s）与请求超时，避免重型语言服务器冷启动被误杀。 */
    static Duration handshakeTimeoutFor(String langKey, Duration requestTimeout) {
        Duration req = requestTimeout == null ? DEFAULT_TIMEOUT : requestTimeout;
        Duration floor = switch (langKey == null ? "" : langKey) {
            case "java" -> JAVA_HANDSHAKE_TIMEOUT;
            case "rust" -> RUST_HANDSHAKE_TIMEOUT;
            default -> DEFAULT_HANDSHAKE_TIMEOUT;
        };
        return req.compareTo(floor) > 0 ? req : floor;
    }

    public static String languageIdForExtension(String ext) {
        String lower = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        return switch (lower) {
            case "ts", "mts", "cts" -> "typescript";
            case "tsx" -> "typescriptreact";
            case "js", "mjs", "cjs" -> "javascript";
            case "jsx" -> "javascriptreact";
            case "py" -> "python";
            case "go" -> "go";
            case "rs" -> "rust";
            case "c", "h" -> "c";
            case "cc", "cpp", "cxx", "hpp", "hh" -> "cpp";
            case "java" -> "java";
            default -> "";
        };
    }

    public static String languageKeyForExtension(String ext) {
        String id = languageIdForExtension(ext);
        return switch (id) {
            case "typescript", "typescriptreact", "javascript", "javascriptreact" -> "typescript";
            case "c", "cpp" -> "cpp";
            default -> id;
        };
    }

    public ServerSpec detectForFile(Path file) {
        String ext = FileNames.extension(file.getFileName().toString());
        String langKey = languageKeyForExtension(ext);
        String langId = languageIdForExtension(ext);
        if (langKey.isEmpty()) {
            return new ServerSpec("", "", List.of(), "暂不支持 ." + ext + " 的 LSP 协议，请使用 code_symbol / search_text");
        }
        Path projectRoot = resolveProjectRoot(langKey, file);
        if (customCommandResolver != null) {
            return new ServerSpec(langKey, langId, Copies.list(customCommandResolver.apply(langKey)),
                installHint(langKey), projectRoot);
        }
        return new ServerSpec(langKey, langId, resolveServerCommand(langKey, file.getParent(), projectRoot),
            installHint(langKey), projectRoot);
    }

    public Map<String, String> statusSummary() {
        Map<String, String> status = new LinkedHashMap<>();
        for (String lang : List.of("typescript", "python", "go", "rust", "cpp", "java")) {
            if (hasAliveClientForLanguage(lang)) {
                status.put(lang, "running");
            } else if (isWarming(lang)) {
                status.put(lang, "warming");
            } else {
                List<String> cmd = customCommandResolver != null ? customCommandResolver.apply(lang)
                    : resolveServerCommand(lang, workspace, workspace);
                status.put(lang,
                    (cmd != null && !cmd.isEmpty()) ? "available (" + cmd.getFirst() + ")" : "not installed");
            }
        }
        return status;
    }

    public LspClient runningClientFor(Path file) {
        if (file == null || file.getFileName() == null) {
            return null;
        }
        String langKey = languageKeyForExtension(FileNames.extension(file));
        if (langKey.isEmpty()) {
            return null;
        }
        Path projectRoot = resolveProjectRoot(langKey, file);
        LspClient existing = clients.get(instanceKey(langKey, projectRoot));
        if (existing != null && existing.isAlive()) {
            return existing;
        }
        if (!projectRoot.equals(workspace)) {
            LspClient rootClient = clients.get(instanceKey(langKey, workspace));
            if (rootClient != null && rootClient.isAlive()) {
                return rootClient;
            }
        }
        return null;
    }

    public LspClient anyRunningClient() {
        for (LspClient client : clients.values()) {
            if (client.isAlive()) {
                return client;
            }
        }
        return null;
    }

    public void notifyFileChanged(Path file) {
        LspClient client = runningClientFor(file);
        if (client == null) {
            return;
        }
        try {
            if (Files.notExists(file)) {
                if (client.isDocumentOpen(file)) {
                    client.didClose(file);
                }
                client.didChangeWatchedFiles(file, LspClient.FILE_DELETED);
                return;
            }
            if (client.isDocumentOpen(file)) {
                client.syncDocument(file, detectForFile(file).languageId());
                client.didSave(file, null);
            }
            client.didChangeWatchedFiles(file, LspClient.FILE_CHANGED);
        } catch (IOException error) {
            LOGGER.debug("通知 LSP 文件变更失败 {}: {}", file, error.getMessage());
        }
    }

    public boolean warmUpAsync(Path file) {
        if (closed.get() || file == null || file.getFileName() == null) {
            return false;
        }
        String langKey = languageKeyForExtension(FileNames.extension(file));
        if (langKey.isEmpty()) {
            return false;
        }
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

    private void runWarmUp(String key, Path file) {
        try {
            if (closed.get() || isInstanceWarm(key)) {
                return;
            }
            ServerSpec spec = detectForFile(file);
            if (spec.command().isEmpty()) {
                warmUpBlockedUntilMs.put(key, clockMillis.getAsLong() + missingBinaryCooldownMs);
                return;
            }
            if (closed.get()) {
                return;
            }
            LspClient started = clientFor(spec);
            if (started != null && started.isAlive() && !closed.get() && Files.isRegularFile(file)
                && !spec.languageId().isEmpty()) {
                try {
                    started.diagnostics(file, spec.languageId(), WARMUP_DIAG_TIMEOUT);
                } catch (IOException | RuntimeException syncError) {
                    LOGGER.debug("LSP 后台预热初始化诊断同步失败 {}: {}", file, syncError.getMessage());
                }
            }
        } catch (IOException | RuntimeException failure) {
            if (!closed.get()) {
                warmUpBlockedUntilMs.putIfAbsent(key, clockMillis.getAsLong() + startupFailureCooldownMs);
                LOGGER.debug("LSP 后台预热失败 [{}]: {}", key, failure.getMessage());
            }
        } finally {
            warmUpThreads.remove(key, Thread.currentThread());
            warmingInstances.remove(key);
            if (closed.get()) {
                LspClient leaked = clients.remove(key);
                if (leaked != null) {
                    leaked.close();
                }
            }
        }
    }

    public LspClient clientFor(ServerSpec spec) throws IOException {
        Checks.isTrue(!closed.get(), () -> new IOException("LspManager 已关闭"));
        Checks.isTrue(spec != null && !spec.command().isEmpty(),
            () -> new IOException(spec == null ? "未知语言服务器" : spec.installHint()));
        Path projectRoot = spec.projectRoot() == null ? workspace : spec.projectRoot().toAbsolutePath().normalize();
        String key = instanceKey(spec.languageKey(), projectRoot);
        Object lock = instanceLocks.computeIfAbsent(key, ignored -> new Object());
        synchronized (lock) {
            Checks.isTrue(!closed.get(), () -> new IOException("LspManager 已关闭"));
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
                    new CrashState(clockMillis.getAsLong(), prev == null ? 0 : prev.consecutiveCrashes()));
                return started;
            } catch (IOException | RuntimeException failure) {
                recordCrash(key, false);
                throw failure;
            }
        }
    }

    private void recordCrash(String key, boolean requireRapidWindow) {
        long now = clockMillis.getAsLong();
        CrashState prev = crashStates.get(key);
        if (requireRapidWindow && (prev == null || now - prev.startedAtMs() >= RAPID_CRASH_WINDOW_MS)) {
            crashStates.remove(key);
            return;
        }
        int crashes = prev == null ? 1 : prev.consecutiveCrashes() + 1;
        crashStates.put(key, new CrashState(now, crashes));
        if (crashes >= MAX_RAPID_CRASHES) {
            warmUpBlockedUntilMs.put(key,
                now + startupFailureCooldownMs * (1L << Math.min(crashes - MAX_RAPID_CRASHES, 3)));
        }
    }

    void registerClientForTest(String languageKey, LspClient client) {
        clients.put(instanceKey(languageKey, workspace), client);
    }

    private String instanceKey(String langKey, Path projectRoot) {
        Path root = (projectRoot == null ? workspace : projectRoot).toAbsolutePath().normalize();
        String norm = root.toString().replace('\\', '/');
        return langKey + "|" + (WINDOWS ? norm.toLowerCase(Locale.ROOT) : norm);
    }

    /** 沿文件目录向上解析最近语言清单根，支持多语言 Monorepo 子工程独立 LSP 实例。 */
    Path resolveProjectRoot(String langKey, Path file) {
        if (file == null) {
            return workspace;
        }
        Path normalized = file.toAbsolutePath().normalize();
        Path startDir = Files.isDirectory(normalized) ? normalized : normalized.getParent();
        if (startDir == null || !startDir.startsWith(workspace)) {
            return workspace;
        }
        Path resolved = switch (langKey) {
            case "rust" -> findRustRoot(startDir);
            case "go" -> findAncestorManifest(startDir, List.of("go.mod"));
            case "typescript" -> {
                Path ts = findAncestorManifest(startDir, List.of("tsconfig.json"));
                yield ts != null ? ts : findAncestorManifest(startDir, List.of("package.json"));
            }
            case "python" -> findAncestorManifest(startDir,
                List.of("pyproject.toml", "pyrightconfig.json", "setup.py", "requirements.txt"));
            case "java" -> findJavaRoot(startDir);
            case "cpp" ->
                findAncestorManifest(startDir, List.of("compile_commands.json", "CMakeLists.txt", "Makefile"));
            default -> workspace;
        };
        return resolved != null ? resolved : workspace;
    }

    private Path findRustRoot(Path startDir) {
        Path nearest = null;
        for (Path cur = startDir; cur != null && cur.startsWith(workspace); cur = parentInWorkspace(cur)) {
            Path cargo = cur.resolve("Cargo.toml");
            if (Files.isRegularFile(cargo)) {
                nearest = nearest == null ? cur : nearest;
                if (readBounded(cargo).contains("[workspace]")) {
                    return cur;
                }
            }
        }
        return nearest;
    }

    private Path findJavaRoot(Path startDir) {
        Path pomDir = findAncestorManifest(startDir, List.of("pom.xml"));
        if (pomDir != null) {
            Path root = pomDir;
            for (Path cur = parentInWorkspace(pomDir); cur != null; cur = parentInWorkspace(cur)) {
                Path pom = cur.resolve("pom.xml");
                if (Files.isRegularFile(pom) && readBounded(pom).contains("<modules>")) {
                    root = cur;
                }
            }
            return root;
        }
        return findAncestorManifest(startDir,
            List.of("settings.gradle.kts", "settings.gradle", "build.gradle.kts", "build.gradle"));
    }

    private Path findAncestorManifest(Path startDir, List<String> manifests) {
        for (Path cur = startDir; cur != null && cur.startsWith(workspace); cur = parentInWorkspace(cur)) {
            for (String name : manifests) {
                if (Files.isRegularFile(cur.resolve(name))) {
                    return cur;
                }
            }
        }
        return null;
    }

    private Path parentInWorkspace(Path cur) {
        return cur == null || cur.equals(workspace) ? null : cur.getParent();
    }

    private List<String> resolveServerCommand(String langKey, Path nearDir, Path projectRoot) {
        Path root = projectRoot == null ? workspace : projectRoot;
        return switch (langKey) {
            case "typescript" -> {
                Path bin = NodeBinaries.find(nearDir, workspace, "typescript-language-server");
                Path effective = bin != null ? bin : resolveOnPath("typescript-language-server");
                yield effective != null ? wrapExecutable(effective, List.of("--stdio")) : List.of();
            }
            case "python" -> {
                for (String bin : List.of("basedpyright-langserver", "pyright-langserver")) {
                    Path resolved = resolvePythonServer(bin, root);
                    if (resolved != null) {
                        yield wrapExecutable(resolved, List.of("--stdio"));
                    }
                }
                Path pylsp = resolvePythonServer("pylsp", root);
                yield pylsp != null ? wrapExecutable(pylsp, List.of()) : List.of();
            }
            case "go" -> wrapOptional(resolveOnPath("gopls"), List.of());
            case "rust" -> wrapOptional(resolveOnPath("rust-analyzer"), List.of());
            case "cpp" -> wrapOptional(resolveOnPath("clangd"), List.of());
            case "java" -> buildJdtlsCommand(root, resolveOnPath("jdtls"));
            default -> List.of();
        };
    }

    static List<String> buildJdtlsCommand(Path projectRoot, Path jdtlsBinary) {
        return buildJdtlsCommand(projectRoot, jdtlsBinary, BuildToolEnvironment.findLombokJar(projectRoot));
    }

    static List<String> buildJdtlsCommand(Path projectRoot, Path jdtlsBinary, Path lombokJar) {
        if (jdtlsBinary == null) {
            return List.of();
        }
        List<String> args = new ArrayList<>();
        Path dataDir = jdtlsDataDir(projectRoot);
        if (dataDir != null) {
            args.add("-data");
            args.add(dataDir.toString());
        }
        if (lombokJar != null) {
            args.add("--jvm-arg=-javaagent:" + lombokJar.toAbsolutePath().normalize());
        }
        return wrapExecutable(jdtlsBinary, args);
    }

    static Path findLombokJar(Path projectRoot, Path m2Repo, Path gradleCache) {
        return BuildToolEnvironment.findLombokJar(projectRoot, m2Repo, gradleCache);
    }

    private Path resolvePythonServer(String binary, Path projectRoot) {
        String binDir = WINDOWS ? "Scripts" : "bin";
        List<Path> venvDirs = new ArrayList<>();
        if (projectRoot != null && !projectRoot.equals(workspace)) {
            venvDirs.add(projectRoot.resolve(".venv").resolve(binDir));
            venvDirs.add(projectRoot.resolve("venv").resolve(binDir));
        }
        venvDirs.add(workspace.resolve(".venv").resolve(binDir));
        venvDirs.add(workspace.resolve("venv").resolve(binDir));
        Path local = ExecutablePath.executableCandidates(venvDirs.stream(), binary, WINDOWS)
            .filter(Files::isRegularFile).findFirst().orElse(null);
        return local != null ? local : resolveOnPath(binary);
    }

    private static String readBounded(Path file) {
        try {
            return Files.isRegularFile(file) && Files.size(file) <= MAX_MANIFEST_BYTES
                ? Files.readString(file, StandardCharsets.UTF_8) : "";
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }

    private static Path jdtlsDataDir(Path projectRoot) {
        String hash = Sha256.hex(projectRoot.toString().getBytes(StandardCharsets.UTF_8)).substring(0, 16);
        try {
            return PilotTemp.directory("jdtls/" + hash);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Path resolveOnPath(String binary) {
        String path = ExecutablePath.inherited(System.getenv());
        if (path == null || path.isBlank()) {
            return null;
        }
        return ExecutablePath.executableCandidates(ExecutablePath.directories(path), binary, WINDOWS)
            .filter(Files::isRegularFile).findFirst().orElse(null);
    }

    private static List<String> wrapOptional(Path executable, List<String> args) {
        return executable == null ? List.of() : wrapExecutable(executable, args);
    }

    private static List<String> wrapExecutable(Path executable, List<String> args) {
        List<String> cmd = new ArrayList<>();
        String lower = executable.getFileName().toString().toLowerCase(Locale.ROOT);
        if (WINDOWS && (lower.endsWith(".cmd") || lower.endsWith(".bat"))) {
            cmd.add("cmd.exe");
            cmd.add("/c");
        }
        cmd.add(executable.toAbsolutePath().toString());
        cmd.addAll(args);
        return List.copyOf(cmd);
    }

    private static String installHint(String langKey) {
        return switch (langKey) {
            case "typescript" ->
                "未找到 typescript-language-server；可改用 code_symbol / code_diagnostics，或安装 typescript-language-server";
            case "python" ->
                "未找到 pyright-langserver / basedpyright-langserver / pylsp；可改用 code_symbol / code_diagnostics";
            case "go" -> "未找到 gopls；可改用 code_symbol / code_diagnostics，或安装 gopls";
            case "rust" -> "未找到 rust-analyzer；可改用 code_symbol / code_diagnostics";
            case "cpp" -> "未找到 clangd；可改用 code_symbol / code_diagnostics";
            case "java" -> "未找到 jdtls；可改用 code_symbol / code_diagnostics（Maven/Gradle）";
            default -> "当前语言暂未配置本地 LSP 服务器；请改用 code_symbol / search_text";
        };
    }

    @Override
    public void close() {
        closed.set(true);
        warmUpThreads.values().forEach(Thread::interrupt);
        warmUpThreads.clear();
        List<LspClient> toClose = new ArrayList<>(clients.values());
        clients.clear();
        toClose.forEach(LspClient::close);
    }
}
