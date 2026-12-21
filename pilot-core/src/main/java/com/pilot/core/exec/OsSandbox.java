package com.pilot.core.exec;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.nativebridge.CodeSourceLocator;
import com.pilot.core.nativebridge.PilotExecClient;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.PilotTemp;
import com.pilot.core.util.Sha256;
import com.pilot.core.workspace.RealPaths;
import com.pilot.kit.PilotBrand;

/**
 * 把一条命令放进当前操作系统能提供的文件系统与回环控制面沙箱。
 *
 * <p>macOS 用 Seatbelt，Linux 用 bubblewrap。两者均默认拒绝工作区外写入，工作区和构建缓存可写，
 * {@code .git}（含 worktree {@code commondir}）的 {@code config}/{@code hooks}/{@code info} 以及
 * {@code .pilot}、{@code .mcp.json} 只读，同时屏蔽宿主敏感凭据目录（{@code ~/.ssh}、{@code ~/.aws}、
 * {@code ~/.gnupg}、{@code ~/.kube}、Pilot 私有数据与桌面端点等）。网络默认放行，但 macOS Seatbelt
 * 会额外阻止访问 Pilot 自身控制端口与桌面 CDP/控制端口；要完全断网可设
 * {@code PILOT_EXECUTION_COMMAND_NETWORK=false}。
 *
 * <p>Windows 用独立运行器创建写入受限令牌，并通过 {@code --deny} 锁定工作区与附加目录的 git 元数据与配置。
 */
public final class OsSandbox {
    private static final Logger LOG = LoggerFactory.getLogger(OsSandbox.class);
    private static final String WINDOWS_RUNNER_NAME = "pilot-sandbox.exe";
    private static final Duration STALE_PROFILE_AGE = Duration.ofHours(1);
    private static final long PRUNE_INTERVAL_MS = TimeUnit.MINUTES.toMillis(5);
    private static final AtomicLong PROFILE_SEQ = new AtomicLong();
    private static final AtomicLong LAST_PROFILE_PRUNE_MS = new AtomicLong();
    private static final List<String> CACHE_DIRS = List.of(".m2", ".gradle", ".npm", ".cache", ".cargo", ".nuget",
        ".pnpm-store", ".pnpm-state", ".local/share/pnpm", ".local/state/pnpm", ".config/pnpm", ".yarn", ".bun",
        ".deno", ".rustup", ".ivy2", ".sbt", ".pub-cache", "go/pkg");
    private static final List<String> MAC_CACHE_DIRS =
        List.of("Library/Caches", "Library/pnpm", "Library/Preferences/pnpm");
    private static final List<String> WINDOWS_LOCAL_APPDATA_CACHE_DIRS =
        List.of("pnpm", "pnpm-cache", "pnpm-store", "npm-cache", "Yarn", "pip", "uv");
    private static final List<String> ENV_CACHE_KEYS = List.of("MAVEN_REPO", "GRADLE_USER_HOME", "NPM_CONFIG_CACHE",
        "PNPM_HOME", "PNPM_STORE_DIR", "NPM_CONFIG_STORE_DIR", "PNPM_CONFIG_STORE_DIR", "YARN_CACHE_FOLDER",
        "CARGO_HOME", "RUSTUP_HOME", "GOPATH", "GOMODCACHE", "GOCACHE", "PIP_CACHE_DIR", "UV_CACHE_DIR",
        "POETRY_CACHE_DIR", "XDG_CACHE_HOME", "BUN_INSTALL", "DENO_DIR", "COREPACK_HOME");
    private static final List<String> SENSITIVE_HOME_SUBPATHS =
        List.of(".ssh", ".aws", ".gnupg", ".kube", ".docker/config.json", ".netrc", ".git-credentials", ".npmrc",
            ".pypirc", ".pgpass", ".config/gh", ".config/gcloud", ".azure", ".bash_history", ".zsh_history",
            "Library/Keychains", ".pilot/run", ".pilot/pilot.db", ".pilot/pilot.db-wal", ".pilot/pilot.db-shm",
            ".pilot/settings.json", ".pilot/workspace-allow.json");
    private static final List<String> DENIED_MAC_MACH_SERVICES = List.of("com.apple.coreservices.appleevents",
        "com.apple.appleevents", "com.apple.pasteboard.1", "com.apple.SecurityServer.authorization");
    private static final Pattern DESKTOP_PORT_JSON = Pattern.compile("\"(?:cdpPort|controlPort)\"\\s*:\\s*(\\d+)");
    private static final Set<Integer> PROTECTED_LOCAL_PORTS = ConcurrentHashMap.newKeySet();
    private static final Set<Path> REGISTERED_SENSITIVE_PATHS = ConcurrentHashMap.newKeySet();
    private static final int MAX_CACHED_WINDOWS_KEYS = 256;
    private static final int WINDOWS_PREPARE_LOCK_STRIPES = 64;
    private static final ConcurrentHashMap<String, Integer> WINDOWS_PROBE_RESULTS = new ConcurrentHashMap<>();
    private static final Set<String> WINDOWS_SMOKE_SUCCESSES = ConcurrentHashMap.newKeySet();
    private static final Set<String> WINDOWS_SMOKE_FAILURES = ConcurrentHashMap.newKeySet();
    private static final Set<String> WINDOWS_PREPARED_KEYS = ConcurrentHashMap.newKeySet();
    private static final Object[] WINDOWS_PREPARE_LOCK_POOL = createLockPool(WINDOWS_PREPARE_LOCK_STRIPES);
    private static final long WINDOWS_PREPARE_TIMEOUT_SECONDS = 180L;

    private static Object[] createLockPool(int count) {
        Object[] stripes = new Object[count];
        for (int i = 0; i < count; i++) {
            stripes[i] = new Object();
        }
        return stripes;
    }

    private static void rememberBounded(Set<String> cache, String key) {
        if (cache.size() >= MAX_CACHED_WINDOWS_KEYS && !cache.contains(key)) {
            cache.clear();
        }
        cache.add(key);
    }

    private static volatile BooleanSupplier runtimeEnabledSupplier;
    private static volatile Supplier<SandboxMode> runtimeModeSupplier;

    private OsSandbox() {
    }

    /** 绑定运行时持久化开关（如 SettingsStore 里的命令沙箱开关）；设为 null 恢复默认关闭。 */
    public static void setEnabledSupplier(BooleanSupplier supplier) {
        runtimeEnabledSupplier = supplier;
    }

    /**
     * 按模式套沙箱：只读不授权工作区写入；工作区可写沿用现有边界；完全访问不套沙箱。
     *
     * @param mode 沙箱模式；{@code null} 时回退到全局开关（保持旧调用方行为）
     */
    public static Launch wrap(List<String> command, Path workspace, List<Path> extraWritable, SandboxMode mode) {
        return wrapMode(command, workspace, Family.current(), networkAllowed(), extraWritable, mode, null);
    }

    /**
     * 带工作目录的模式包装：Windows 运行器自己设置子进程 cwd，必须显式传 {@code --workdir}；
     * macOS/Linux 由 ProcessBuilder 设置 cwd，不用重复传。
     */
    public static Launch wrap(List<String> command, Path workspace, List<Path> extraWritable, SandboxMode mode,
        Path workdir) {
        return wrapMode(command, workspace, Family.current(), networkAllowed(), extraWritable, mode, workdir);
    }

    static Launch wrapMode(List<String> command, Path workspace, Family family, boolean network,
        List<Path> extraWritable, SandboxMode mode, Path workdir) {
        if (mode == null) {
            return wrap(command, workspace, family, network, extraWritable, null);
        }
        if (!mode.sandboxed()) {
            return new Launch(List.copyOf(command), "隔离：已关闭（完全访问模式，命令直接在本机执行）", false);
        }
        Path root = real(workspace);
        boolean writable = mode.workspaceWritable();
        List<Path> writeRoots = writable ? writableRoots(root, family, extraWritable) : List.of();
        List<Path> locked = writable ? protectedWrites(root, extraWritable) : List.of();
        List<Path> projectRoots = RealPaths.visible(root, extraWritable, false);
        List<Path> sensitiveReads = protectedReads(projectRoots);
        Set<Integer> blockedPorts = protectedLocalPorts();
        boolean readOnly = mode == SandboxMode.READ_ONLY;
        return switch (family) {
            case MAC -> mac(command, root, writeRoots, locked, sensitiveReads, blockedPorts, network, readOnly);
            case LINUX -> linux(command, root, writeRoots, locked, sensitiveReads, network, readOnly);
            case WINDOWS -> windows(command, root, writeRoots, locked, readOnly, workdir);
        };
    }

    /** 绑定运行时沙箱模式（设置页里的只读 / 工作区可写 / 完全访问）；null 恢复默认。 */
    public static void setModeSupplier(Supplier<SandboxMode> supplier) {
        runtimeModeSupplier = supplier;
    }

    /**
     * 当前生效的沙箱模式：显式 {@code -Dpilot.os.sandbox} 与严格模式优先，其次是运行时模式，
     * 最后按平台可用性回退（可用则工作区可写，不可用则显式完全访问）。
     */
    public static SandboxMode currentMode() {
        String explicit = System.getProperty("pilot.os.sandbox");
        if (explicit != null && !explicit.isBlank()) {
            return Boolean.parseBoolean(explicit.strip()) ? SandboxMode.WORKSPACE_WRITE
                : SandboxMode.DANGER_FULL_ACCESS;
        }
        if (strictMode()) {
            return SandboxMode.WORKSPACE_WRITE;
        }
        // 旧的布尔开关仍被设置页复用：显式关掉时直接落到完全访问，不能被下面的模式兜底覆盖成工作区可写。
        BooleanSupplier enabled = runtimeEnabledSupplier;
        if (enabled != null && !enabled.getAsBoolean()) {
            return SandboxMode.DANGER_FULL_ACCESS;
        }
        Supplier<SandboxMode> supplier = runtimeModeSupplier;
        if (supplier != null) {
            SandboxMode mode = supplier.get();
            if (mode != null) {
                return mode;
            }
        }
        return sandboxAvailable() ? SandboxMode.WORKSPACE_WRITE : SandboxMode.DANGER_FULL_ACCESS;
    }

    /** 当前命令沙箱是否生效：只有运行时档位显式为「完全访问」才算未启用。 */
    public static boolean isSandboxEnabled() {
        // 不用 currentMode()：未选档位时它会按平台能力兜底成工作区可写，这里必须如实报告开关本身。
        String explicit = System.getProperty("pilot.os.sandbox");
        if (explicit != null && !explicit.isBlank()) {
            return Boolean.parseBoolean(explicit.strip());
        }
        if (strictMode()) {
            return true;
        }
        BooleanSupplier enabled = runtimeEnabledSupplier;
        if (enabled != null && !enabled.getAsBoolean()) {
            return false;
        }
        Supplier<SandboxMode> supplier = runtimeModeSupplier;
        if (supplier == null) {
            return true;
        }
        SandboxMode mode = supplier.get();
        return mode == null || mode.sandboxed();
    }

    /** 返回当前操作系统平台支持的沙箱机制简述，供前端设置页展示跨平台能力状态。 */
    public static String platformSandboxSummary() {
        return switch (Family.current()) {
            case MAC -> hasNativeExecSandboxFor(Family.MAC) ? "macOS 原生 Seatbelt（pilot-exec）就绪"
                : (Files.isExecutable(Path.of("/usr/bin/sandbox-exec")) ? "macOS Seatbelt 就绪"
                    : "macOS 未检测到原生沙箱（pilot-exec / sandbox-exec）");
            case LINUX -> findBwrap(null) != null ? "Linux bubblewrap 就绪" : "Linux 未检测到 bubblewrap (bwrap)";
            case WINDOWS -> windowsSandboxSummary();
        };
    }

    private static String windowsSandboxSummary() {
        Path runner = windowsRunner();
        if (runner == null) {
            return "Windows 未找到 pilot-sandbox.exe（fail-closed：命令不会执行，可用 scripts/build-windows-sandbox.ps1 构建）";
        }
        if (WINDOWS_SMOKE_FAILURES.contains(runnerFingerprint(runner))) {
            return "Windows 受限令牌运行器存在但冒烟未通过（当前环境限制受限令牌子进程启动，可运行 scripts/repair-windows-sandbox-acl.ps1 排查）";
        }
        return "Windows 受限令牌运行器就绪";
    }

    private static boolean hasNativeExecSandboxFor(Family family) {
        if (family != Family.MAC) {
            return false;
        }
        return PilotExecClient.probe().filter(info -> info.sandboxAvailable() && "macos".equalsIgnoreCase(info.os()))
            .isPresent();
    }

    /** Windows 是否找到了运行器；fail-closed 模式下这决定命令能不能跑。 */
    public static boolean windowsRunnerPresent() {
        return HostOs.isWindows() && windowsRunner() != null;
    }

    /**
     * 在真正启动受限命令并开始 15s/30s 静默计时之前，先单独完成一次幂等的工作区与缓存 NTFS 权限授权（--prepare），
     * 避免大工作区或 .m2 首次铺 ACL 时把命令本身的超时耗死；同一 JVM 对同一配置只准备一次。
     *
     * @return {@code null} 表示已就绪或无需准备；非空文本表示 fail-closed 拒绝原因
     */
    public static String prepareWindowsWorkspace(Path workspace, List<Path> extraWritable, SandboxMode mode) {
        if (!HostOs.isWindows() || mode != SandboxMode.WORKSPACE_WRITE
            || !"true".equalsIgnoreCase(System.getProperty("pilot.windows.sandbox.smoke", "true"))) {
            return null;
        }
        Path runner = windowsRunner();
        if (runner == null || !Files.isRegularFile(runner)) {
            return null;
        }
        Path root = real(workspace);
        List<Path> writable = writableRoots(root, Family.WINDOWS, extraWritable);
        List<Path> writeRoots = windowsWriteRoots(writable, root);
        List<Path> locked = protectedWrites(root, extraWritable);
        Path temp = sandboxTempDirectory(root);
        StringBuilder keyBuilder =
            new StringBuilder(runnerFingerprint(runner)).append('\0').append(root).append('\0').append(temp);
        for (Path writeRoot : writeRoots) {
            keyBuilder.append('\0').append(writeRoot);
        }
        for (Path deny : locked) {
            if (Files.exists(deny)) {
                keyBuilder.append('\0').append(deny);
            }
        }
        String key = keyBuilder.toString();
        if (WINDOWS_PREPARED_KEYS.contains(key)) {
            return null;
        }
        Object lock = WINDOWS_PREPARE_LOCK_POOL[(key.hashCode() & 0x7fffffff) % WINDOWS_PREPARE_LOCK_STRIPES];
        synchronized (lock) {
            if (WINDOWS_PREPARED_KEYS.contains(key)) {
                return null;
            }
            List<String> argv = new ArrayList<>();
            argv.add(runner.toString());
            argv.add("--prepare");
            argv.add("--workspace");
            argv.add(root.toString());
            argv.add("--temp");
            argv.add(temp.toString());
            for (Path writeRoot : writeRoots) {
                argv.add("--write");
                argv.add(writeRoot.toString());
            }
            for (Path deny : locked) {
                if (Files.exists(deny)) {
                    argv.add("--deny");
                    argv.add(deny.toString());
                }
            }
            try {
                Process process = new ProcessBuilder(argv).redirectErrorStream(true).start();
                StringBuilder out = new StringBuilder();
                Thread reader = new Thread(() -> {
                    try {
                        out.append(new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
                    } catch (IOException ignored) {
                        // 子进程强制中止时流关闭，忽略读尾异常。
                    }
                }, "pilot-sandbox-prepare-reader");
                reader.setDaemon(true);
                reader.start();
                if (!process.waitFor(WINDOWS_PREPARE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    return "隔离：命令未启动（Windows 沙箱首次授权工作区或构建缓存超时，请先在宿主机运行 scripts/repair-windows-sandbox-acl.ps1 或切换沙箱模式后重试）";
                }
                try {
                    reader.join(2_000L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                int exit = process.exitValue();
                if (exit == 0) {
                    rememberBounded(WINDOWS_PREPARED_KEYS, key);
                    return null;
                }
                String detail = out.toString().strip();
                if (detail.contains("unknown option --prepare")) {
                    rememberBounded(WINDOWS_PREPARED_KEYS, key);
                    return null;
                }
                return "隔离：命令未启动（Windows 沙箱工作区授权失败，退出码 " + exit + (detail.isBlank() ? "" : "：" + detail) + "）";
            } catch (IOException e) {
                return "隔离：命令未启动（无法运行 Windows 沙箱授权准备：" + e.getMessage() + "）";
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "隔离：命令未启动（Windows 沙箱工作区权限初始化被中断）";
            }
        }
    }

    /**
     * 当前平台是否真的能建立沙箱。作为命令沙箱开关的默认值：能建立就默认开启（和 DSH 一样默认受隔离），
     * 平台没有可用后端时默认关闭，避免把每条命令都直接拒掉。
     */
    public static boolean sandboxAvailable() {
        return switch (Family.current()) {
            case WINDOWS -> windowsRunner() != null;
            case MAC -> hasNativeExecSandboxFor(Family.MAC) || Files.isExecutable(Path.of("/usr/bin/sandbox-exec"));
            case LINUX -> findBwrap(null) != null;
        };
    }

    /** 当前平台能提供的隔离强度：Windows 受限令牌是 partial（硬链接、读盘不受限），其余是 full。 */
    public static String enforcement() {
        return HostOs.isWindows() ? "partial" : "full";
    }

    public enum Family {
        MAC, LINUX, WINDOWS;

        static Family current() {
            if (HostOs.isMac()) {
                return MAC;
            }
            if (HostOs.isWindows()) {
                return WINDOWS;
            }
            return LINUX;
        }
    }

    /** @param enforced 这次启动是否真的进了系统沙箱 */
    public record Launch(List<String> command, String label, boolean enforced, Path profileFile, Path tempDir) {
        public Launch(List<String> command, String label, boolean enforced) {
            this(command, label, enforced, null, null);
        }

        public Launch(List<String> command, String label, boolean enforced, Path profileFile) {
            this(command, label, enforced, profileFile, null);
        }

        public void cleanup() {
            deleteProfileFile(profileFile);
        }

        public void cleanupOnExit(Process process) {
            if (profileFile == null) {
                return;
            }
            if (process == null) {
                deleteProfileFile(profileFile);
                return;
            }
            process.onExit().whenComplete((p, err) -> deleteProfileFile(profileFile));
        }

        public void cleanupOnExit(Long pid) {
            if (profileFile == null) {
                return;
            }
            if (pid == null) {
                deleteProfileFile(profileFile);
                return;
            }
            ProcessHandle.of(pid).ifPresentOrElse(
                handle -> handle.onExit().whenComplete((ph, err) -> deleteProfileFile(profileFile)),
                () -> deleteProfileFile(profileFile));
        }
    }

    /** 登记需禁止沙箱子进程连接的本机控制端口（如 Pilot 服务端口）。 */
    public static void protectLocalPort(int port) {
        if (port > 0 && port <= 65535) {
            PROTECTED_LOCAL_PORTS.add(port);
        }
    }

    public static void unprotectLocalPort(int port) {
        PROTECTED_LOCAL_PORTS.remove(port);
    }

    /** 登记额外需禁止沙箱子进程读取的宿主敏感文件或目录（如自定义数据目录或桌面端点）。 */
    public static void registerSensitivePath(Path path) {
        if (path != null) {
            REGISTERED_SENSITIVE_PATHS.add(real(path));
        }
    }

    public static void unregisterSensitivePath(Path path) {
        if (path != null) {
            REGISTERED_SENSITIVE_PATHS.remove(real(path));
        }
    }

    /** 当前需拦截回环访问的本机端口集合（含已登记的服务端口与运行中 Electron 桌面的 CDP/控制端口）。 */
    public static Set<Integer> protectedLocalPorts() {
        Set<Integer> ports = new LinkedHashSet<>(PROTECTED_LOCAL_PORTS);
        for (Path endpoint : desktopEndpointCandidates()) {
            readDesktopPorts(endpoint, ports);
        }
        return Set.copyOf(ports);
    }

    public static Launch wrap(List<String> command, Path workspace) {
        return wrap(command, workspace, List.of());
    }

    /** @param extraWritable 同一项目关联的其他目录：与工作区一样可写，{@code .git}/{@code .pilot} 元数据仍只读 */
    public static Launch wrap(List<String> command, Path workspace, List<Path> extraWritable) {
        return wrap(command, workspace, Family.current(), networkAllowed(), extraWritable, null);
    }

    /**
     * 按会话或项目覆盖开关决定是否套用 OS 沙箱（显式 {@code -Dpilot.os.sandbox} 与严格模式优先级更高）。
     */
    public static Launch wrap(List<String> command, Path workspace, List<Path> extraWritable, Boolean enabledOverride) {
        return wrap(command, workspace, Family.current(), networkAllowed(), extraWritable, enabledOverride);
    }

    static Launch wrap(List<String> command, Path workspace, Family family, boolean network) {
        return wrap(command, workspace, family, network, List.of(), null);
    }

    static Launch wrap(List<String> command, Path workspace, Family family, boolean network, List<Path> extraWritable) {
        return wrap(command, workspace, family, network, extraWritable, null);
    }

    static Launch wrap(List<String> command, Path workspace, Family family, boolean network, List<Path> extraWritable,
        Boolean enabledOverride) {
        if (!enabled(enabledOverride)) {
            return new Launch(List.copyOf(command), "隔离：未启用（命令沙箱未开启，命令在本机执行，可在设置中开启）", false);
        }
        Path root = real(workspace);
        List<Path> writable = writableRoots(root, family, extraWritable);
        List<Path> locked = protectedWrites(root, extraWritable);
        List<Path> projectRoots = RealPaths.visible(root, extraWritable, false);
        List<Path> sensitiveReads = protectedReads(projectRoots);
        Set<Integer> blockedPorts = protectedLocalPorts();
        return switch (family) {
            case MAC -> mac(command, root, writable, locked, sensitiveReads, blockedPorts, network, false);
            case LINUX -> linux(command, root, writable, locked, sensitiveReads, network, false);
            case WINDOWS -> windows(command, root, writable, locked, false);
        };
    }

    static boolean networkAllowed() {
        String property = System.getProperty("pilot.execution.command-network");
        if (property != null && !property.isBlank()) {
            return Boolean.parseBoolean(property.strip());
        }
        String env = System.getenv("PILOT_EXECUTION_COMMAND_NETWORK");
        if (env != null && !env.isBlank()) {
            return Boolean.parseBoolean(env.strip());
        }
        return true;
    }

    private static boolean enabled() {
        return enabled(null);
    }

    private static boolean enabled(Boolean enabledOverride) {
        String explicit = System.getProperty("pilot.os.sandbox");
        if (explicit != null && !explicit.isBlank()) {
            return !"false".equalsIgnoreCase(explicit.strip());
        }
        if (strictMode()) {
            return true;
        }
        if (enabledOverride != null) {
            return enabledOverride;
        }
        BooleanSupplier supplier = runtimeEnabledSupplier;
        if (supplier != null) {
            return supplier.getAsBoolean();
        }
        if (hasWindowsRunnerConfigured()) {
            return true;
        }
        return false;
    }

    /** 只认显式配置：自动发现到运行器不会因此把默认关闭的沙箱悄悄打开，仍由界面开关决定。 */
    private static boolean hasWindowsRunnerConfigured() {
        String prop = System.getProperty("pilot.windows.sandbox.runner");
        if (prop != null && !prop.isBlank()) {
            return true;
        }
        String env = System.getenv("PILOT_WINDOWS_SANDBOX_RUNNER");
        return env != null && !env.isBlank();
    }

    static boolean strictMode() {
        String property = System.getProperty("pilot.sandbox.strict");
        if (property != null && !property.isBlank()) {
            return Boolean.parseBoolean(property.strip());
        }
        String env = System.getenv("PILOT_SANDBOX_STRICT");
        return env != null && Boolean.parseBoolean(env.strip());
    }

    private static Launch mac(List<String> command, Path workspace, List<Path> writable, List<Path> locked,
        List<Path> sensitiveReads, Set<Integer> blockedPorts, boolean network, boolean readOnly) {
        Path readOnlyTemp = readOnly ? ensureSandboxTempDirectory(workspace) : null;
        if (hasNativeExecSandboxFor(Family.MAC)) {
            var spec = new PilotExecClient.SandboxSpec(readOnly ? null : workspace, null, readOnlyTemp, writable,
                locked, sensitiveReads, blockedPorts, network, readOnly, command);
            var nativeCmd = PilotExecClient.buildSandboxCommand(spec);
            if (nativeCmd.isPresent()) {
                return new Launch(nativeCmd.get(), label("macOS Seatbelt (pilot-exec)", network, readOnly), true, null,
                    readOnlyTemp);
            }
        }
        Path sandboxExec = Path.of("/usr/bin/sandbox-exec");
        if (!Files.isExecutable(sandboxExec)) {
            String reason = "隔离：未启用（找不到 /usr/bin/sandbox-exec" + (strictMode() ? "，严格沙箱模式下拒绝在本机裸跑）" : "，命令在本机执行）");
            return strictMode() ? refused(reason) : new Launch(List.copyOf(command), reason, false);
        }
        List<Path> effectiveWritable = readOnly && readOnlyTemp != null ? readOnlyWritableRoots(workspace, readOnlyTemp)
            : writable;
        String profile = seatbeltProfile(effectiveWritable, locked, sensitiveReads, blockedPorts, network);
        Path file;
        try {
            file = profileFile(profile);
        } catch (IOException e) {
            String reason =
                "隔离：未启用（Seatbelt 配置写不出去：" + e.getMessage() + (strictMode() ? "，严格沙箱模式下拒绝在本机裸跑）" : "，命令在本机执行）");
            return strictMode() ? refused(reason) : new Launch(List.copyOf(command), reason, false);
        }
        List<String> argv = new ArrayList<>();
        argv.add(sandboxExec.toString());
        argv.add("-f");
        argv.add(file.toString());
        argv.add("--");
        argv.addAll(command);
        return new Launch(List.copyOf(argv), label("macOS Seatbelt", network, readOnly), true, file, readOnlyTemp);
    }

    private static Path ensureSandboxTempDirectory(Path workspace) {
        Path dir = sandboxTempDirectory(workspace);
        try {
            Files.createDirectories(dir);
            return real(dir);
        } catch (IOException e) {
            LOG.debug("创建只读沙箱私有临时目录 {} 失败：{}", dir, e.getMessage());
            return dir;
        }
    }

    private static List<Path> readOnlyWritableRoots(Path workspace, Path canonicalTemp) {
        Set<Path> roots = new LinkedHashSet<>();
        roots.add(canonicalTemp);
        Path rawTemp = sandboxTempDirectory(workspace);
        if (rawTemp != null) {
            roots.add(rawTemp);
        }
        return List.copyOf(roots);
    }

    /**
     * Windows 写入限制（fail-closed）。
     *
     * <p>和 DSH 的 windows-acl 后端一致：运行器缺失、建不出令牌、或冒烟起不来子进程时，命令**不运行**，
     * 交给调用方一条可行动的拒绝原因；绝不静默降级到本机裸跑。需要临时放开时走显式的 unsandboxed 审批。
     * 运行器参数：{@code --probe} 只建令牌；正式启动再带 {@code --workspace}、{@code --temp}、
     * 若干 {@code --write}、{@code --deny} 和命令。
     */
    static Launch windows(List<String> command, Path workspace, List<Path> writable) {
        return windows(command, workspace, writable, List.of());
    }

    static Launch windows(List<String> command, Path workspace, List<Path> writable, List<Path> locked) {
        return windows(command, workspace, writable, locked, false);
    }

    static Launch windows(List<String> command, Path workspace, List<Path> writable, List<Path> locked,
        boolean readOnly) {
        return windows(command, workspace, writable, locked, readOnly, null);
    }

    static Launch windows(List<String> command, Path workspace, List<Path> writable, List<Path> locked,
        boolean readOnly, Path workdir) {
        Path runner = windowsRunner();
        if (runner == null) {
            return refused("隔离：命令未启动（未找到 Windows 受限令牌运行器 pilot-sandbox.exe，"
                + "先运行 scripts/build-windows-sandbox.ps1；要让命令在本机执行请显式申请脱离沙箱）");
        }
        if (!Files.isRegularFile(runner)) {
            return refused("隔离：命令未启动（Windows 写入限制运行器缺失，沙箱未能建立）");
        }
        int status;
        try {
            status = probe(runner);
        } catch (IOException e) {
            return refused("隔离：命令未启动（Windows 沙箱未能建立：" + e.getMessage() + "）");
        }
        if (status != 0) {
            return refused("隔离：命令未启动（Windows 受限令牌建立失败，沙箱未能建立，退出码 " + status + "）");
        }
        if (!smokePassed(runner)) {
            return refused(
                "隔离：命令未启动（Windows 受限令牌无法启动子进程，沙箱未能建立；" + "运行 scripts/repair-windows-sandbox-acl.ps1 排查文件权限后重试）");
        }
        Path temp = sandboxTempDirectory(workspace);
        List<String> argv = new ArrayList<>();
        argv.add(runner.toString());
        argv.add("--workspace");
        argv.add(workspace.toString());
        argv.add("--temp");
        argv.add(temp.toString());
        if (workdir != null && !sameDirectory(workdir, workspace)) {
            argv.add("--workdir");
            argv.add(workdir.toString());
        }
        if (readOnly) {
            // 只读模式：不授权工作区写入，只保留私有临时目录。
            argv.add("--read-only");
        } else {
            for (Path root : windowsWriteRoots(writable, workspace)) {
                argv.add("--write");
                argv.add(root.toString());
            }
            for (Path deny : locked) {
                if (Files.exists(deny)) {
                    argv.add("--deny");
                    argv.add(deny.toString());
                }
            }
        }
        argv.add("--");
        argv.addAll(command);
        String modeText =
            readOnly ? "partial：工作区只读，只有本次私有临时目录可写，读盘和网络仍按系统原样" : "partial：写入已限制，工作区、构建缓存与本次私有临时目录可写，读盘和网络仍按系统原样";
        return new Launch(List.copyOf(argv), "隔离：Windows 受限令牌（" + modeText + "）", true);
    }

    /**
     * 本次命令的私有临时目录。
     *
     * <p>运行器拒绝把临时目录放在工作区里（否则它直接继承工作区授权，私有临时目录形同虚设）。数据目录
     * 默认是工作区下的 {@code .pilot}，这种情况退回系统临时目录；数据目录在别的盘（推荐配置）时用
     * {@code <数据目录>/tmp}，不再往系统盘写。
     */
    static Path sandboxTempDirectory(Path workspace) {
        String name = "sandbox-" + Integer.toUnsignedString(workspace.toString().hashCode());
        Path root = real(PilotTemp.root());
        if (!root.startsWith(real(workspace))) {
            return real(PilotTemp.directory(name));
        }
        return real(Path.of(System.getProperty("java.io.tmpdir", "/tmp"))).resolve(name);
    }

    /**
     * 交给运行器做 {@code --write} 的目录。工作区已由 {@code --workspace} 传过去，系统临时目录由
     * {@code --temp} 换成这次私有的子目录，两者都不再传——尤其系统临时目录根必须排除，
     * 否则整个用户临时目录都变成可写，私有临时目录就形同虚设。
     * 运行器只会授权真实存在的路径，未安装的缓存目录不传，避免整条命令因路径不存在而拒跑。
     */
    static List<Path> windowsWriteRoots(List<Path> writable, Path workspace) {
        Path systemTemp = real(Path.of(System.getProperty("java.io.tmpdir", "/tmp")));
        List<Path> roots = new ArrayList<>();
        for (Path root : writable) {
            if (sameDirectory(root, workspace) || sameDirectory(root, systemTemp) || !Files.isDirectory(root)) {
                continue;
            }
            roots.add(root);
        }
        return roots;
    }

    /**
     * 同一个目录可能以短名（8.3）和长名两种形式出现，{@code Path.equals} 比不出来。
     * Windows 上 {@code java.io.tmpdir} 默认就是短名，直接按字符串比会把系统临时目录漏进去。
     */
    private static boolean sameDirectory(Path left, Path right) {
        if (left.equals(right)) {
            return true;
        }
        try {
            return Files.exists(left) && Files.exists(right) && Files.isSameFile(left, right);
        } catch (IOException ignored) {
            return false;
        }
    }

    /**
     * 未显式配置时按产品目录约定自动寻找 runner：数据目录 {@code bin}、jar 同级 {@code bin}、jar 上级 {@code bin}。
     *
     * <p>自动发现会执行数据目录下的同名程序，{@code .pilot} 默认被 .gitignore 忽略；只认固定文件名和普通文件。
     * 设 {@code -Dpilot.windows.sandbox.autodiscover=false} 可关闭自动发现，只认显式配置。
     */
    static Path windowsRunner() {
        String configured = System.getProperty("pilot.windows.sandbox.runner", "");
        if (configured.isBlank()) {
            configured = System.getenv("PILOT_WINDOWS_SANDBOX_RUNNER");
        }
        if (configured != null && !configured.isBlank()) {
            return Path.of(configured);
        }
        if (!autodiscoverEnabled()) {
            return null;
        }
        for (Path candidate : windowsRunnerCandidates()) {
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static boolean autodiscoverEnabled() {
        String property = System.getProperty("pilot.windows.sandbox.autodiscover");
        return property == null || !"false".equalsIgnoreCase(property.strip());
    }

    private static List<Path> windowsRunnerCandidates() {
        List<Path> candidates = new ArrayList<>();
        Path data = dataDirectory();
        if (data != null) {
            candidates.add(data.resolve("bin").resolve(WINDOWS_RUNNER_NAME));
        }
        Path codeDir = codeSourceDirectory();
        if (codeDir != null) {
            candidates.add(codeDir.resolve("bin").resolve(WINDOWS_RUNNER_NAME));
            Path parent = codeDir.getParent();
            if (parent != null) {
                candidates.add(parent.resolve("bin").resolve(WINDOWS_RUNNER_NAME));
            }
            // 源码态启动目录不一定是仓库根（例如从 scripts/ 启动），从 classes 向上找仓库根的 .pilot/bin。
            Path cursor = codeDir;
            for (int depth = 0; depth < 4 && cursor != null; depth++) {
                candidates.add(cursor.resolve(".pilot").resolve("bin").resolve(WINDOWS_RUNNER_NAME));
                cursor = cursor.getParent();
            }
        }
        return candidates;
    }

    /** 当前代码来源目录：源码态是 classes 目录，发行包是 jar 所在目录（兼容 Spring Boot jar:nested: URI）。 */
    private static Path codeSourceDirectory() {
        return CodeSourceLocator.resolveArchiveOrClassesDir(OsSandbox.class);
    }

    /** 数据目录：显式 pilot.data.dir / PILOT_DATA_DIR 优先，否则当前目录下的 .pilot。 */
    private static Path dataDirectory() {
        Path configured = configuredDataDirectory();
        if (configured != null) {
            return configured;
        }
        String userDir = System.getProperty("user.dir", "");
        return userDir.isBlank() ? null : real(Path.of(userDir, ".pilot"));
    }

    /** 只认显式配置的数据目录；敏感路径屏蔽保持原语义，不因默认布局误伤工作区内的普通文件。 */
    private static Path configuredDataDirectory() {
        String configured = System.getProperty("pilot.data.dir", "");
        if (configured.isBlank()) {
            configured = System.getenv("PILOT_DATA_DIR");
        }
        if (configured == null || configured.isBlank()) {
            return null;
        }
        return real(Path.of(configured));
    }

    private static int probe(Path runner) throws IOException {
        String key = runnerFingerprint(runner);
        Integer cached = WINDOWS_PROBE_RESULTS.get(key);
        if (cached != null) {
            return cached;
        }
        int status = runProbe(runner);
        if (status >= 0) {
            if (WINDOWS_PROBE_RESULTS.size() >= MAX_CACHED_WINDOWS_KEYS) {
                WINDOWS_PROBE_RESULTS.clear();
            }
            WINDOWS_PROBE_RESULTS.put(key, status);
        }
        return status;
    }

    private static int runProbe(Path runner) throws IOException {
        Process process = new ProcessBuilder(runner.toString(), "--probe").redirectErrorStream(true).start();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return -1;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return -1;
        }
        return process.exitValue();
    }

    /**
     * --probe 只证明能建令牌，不能证明子进程能初始化；实测一次 git 才能发现 NUL 权限这类环境不兼容。
     * 通过与失败结果按运行器路径 + 修改时间 + 大小缓存，避免每条命令重复冒烟，同时重建 runner 后自动失效；
     * {@code -Dpilot.windows.sandbox.smoke=false} 可跳过冒烟（测试用）。
     */
    private static boolean smokePassed(Path runner) {
        if (!"true".equalsIgnoreCase(System.getProperty("pilot.windows.sandbox.smoke", "true"))) {
            return true;
        }
        String key = runnerFingerprint(runner);
        if (WINDOWS_SMOKE_SUCCESSES.contains(key)) {
            return true;
        }
        if (WINDOWS_SMOKE_FAILURES.contains(key)) {
            return false;
        }
        if (runSmoke(runner)) {
            rememberBounded(WINDOWS_SMOKE_SUCCESSES, key);
            return true;
        }
        rememberBounded(WINDOWS_SMOKE_FAILURES, key);
        return false;
    }

    private static String runnerFingerprint(Path runner) {
        try {
            Path normalized = runner.toAbsolutePath().normalize();
            return normalized + "|" + Files.getLastModifiedTime(normalized).toMillis() + "|" + Files.size(normalized);
        } catch (IOException ignored) {
            return runner.toString();
        }
    }

    private static boolean runSmoke(Path runner) {
        Path dir = null;
        Path temp = null;
        try {
            // 冒烟的工作区和私有临时目录必须是两个独立目录：运行器拒绝把临时目录放进工作区。
            // 用系统临时目录而不是数据目录，避免数据目录里的沙箱 ACL 影响冒烟结论。
            dir = Files.createTempDirectory("pilot-smoke-");
            temp = Files.createTempDirectory("pilot-smoke-tmp-");
            // 用 git 而不是 cmd 做冒烟：cmd 能启动不代表工具链可用，git 会打开 NUL 并加载 MSYS 运行时，
            // 是受限令牌写限制最容易撞上的地方；git 起不来时沙箱对开发工作就是负收益。
            Process process = new ProcessBuilder(runner.toString(), "--workspace", dir.toString(), "--temp",
                temp.toString(), "--", "cmd", "/c", "git", "--version").redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectErrorStream(true).start();
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return false;
            }
            return process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            if (dir != null) {
                FileTrees.deleteBestEffort(dir);
            }
            if (temp != null) {
                FileTrees.deleteBestEffort(temp);
            }
        }
    }

    private static Launch refused(String label) {
        return new Launch(List.of(), label, false);
    }

    private static Launch linux(List<String> command, Path workspace, List<Path> writable, List<Path> locked,
        List<Path> sensitiveReads, boolean network, boolean readOnly) {
        Path bwrap = findBwrap(workspace);
        if (bwrap == null) {
            if (strictMode()) {
                return refused("隔离：命令未启动（严格沙箱模式下找不到 bwrap，请先安装 bubblewrap）");
            }
            return new Launch(List.copyOf(command), "隔离：未启用（找不到 bwrap，命令在本机执行。安装 bubblewrap 后才会限制文件系统）", false);
        }
        return new Launch(bwrapCommand(bwrap, writable, locked, sensitiveReads, network, command),
            label("Linux bubblewrap", network, readOnly), true);
    }

    static String seatbeltProfile(List<Path> writable, List<Path> locked, boolean network) {
        return seatbeltProfile(writable, locked, protectedReads(writable), protectedLocalPorts(), network);
    }

    static String seatbeltProfile(List<Path> writable, List<Path> locked, List<Path> sensitiveReads,
        Set<Integer> blockedPorts, boolean network) {
        Path profileDir = profileDirectory();
        StringBuilder profile = new StringBuilder();
        profile.append("(version 1)\n(deny default)\n");
        profile.append("(allow file-read*)\n(allow file-read-metadata)\n");
        for (Path secret : sensitiveReads) {
            profile.append("(deny file-read* (subpath \"").append(escape(secret)).append("\"))\n");
        }
        for (Path root : writable) {
            profile.append("(allow file-write* (subpath \"").append(escape(root)).append("\"))\n");
        }

        profile.append("(allow process*)\n(allow signal)\n(allow sysctl-read)\n");
        profile.append("(allow mach*)\n");
        for (String service : DENIED_MAC_MACH_SERVICES) {
            profile.append("(deny mach-lookup (global-name \"").append(service).append("\"))\n");
        }
        profile.append("(allow ipc-posix*)\n");
        profile.append("(allow file-ioctl)\n(allow file-map-executable)\n(allow system-socket)\n");
        // git、编译器与交互式 PTY 命令会读写这些基础和伪终端设备；不放行时 git status 或 openpty() 会报 Operation not permitted。
        for (String device : List.of("/dev/null", "/dev/zero", "/dev/urandom", "/dev/random", "/dev/tty", "/dev/ptmx",
            "/dev/dtracehelper")) {
            profile.append("(allow file-read* (literal \"").append(device).append("\"))\n");
            profile.append("(allow file-write* (literal \"").append(device).append("\"))\n");
        }
        profile.append("(allow pseudo-tty)\n");
        profile.append("(allow file-read* (regex #\"^/dev/ttys[0-9]+$\"))\n");
        profile.append("(allow file-write* (regex #\"^/dev/ttys[0-9]+$\"))\n");
        for (Path path : locked) {
            profile.append("(deny file-write* (subpath \"").append(escape(path)).append("\"))\n");
        }
        profile.append("(deny file-write* (subpath \"").append(escape(profileDir)).append("\"))\n");
        if (network) {
            profile.append("(allow network*)\n");
            for (int port : blockedPorts) {
                profile.append("(deny network-outbound (remote ip \"localhost:").append(port).append("\"))\n");
            }
        } else {
            profile.append("(deny network*)\n");
        }
        return profile.toString();
    }

    static List<String> bwrapCommand(Path bwrap, List<Path> writable, List<Path> locked, boolean network,
        List<String> command) {
        return bwrapCommand(bwrap, writable, locked, List.of(), network, command);
    }

    static List<String> bwrapCommand(Path bwrap, List<Path> writable, List<Path> locked, List<Path> sensitiveReads,
        boolean network, List<String> command) {
        List<String> argv = new ArrayList<>();
        argv.add(bwrap.toString());
        argv.add("--die-with-parent");
        // 隔离终端控制会话，防范 TIOCSTI 终端按键注入。
        argv.add("--new-session");
        argv.add("--ro-bind");
        argv.add("/");
        argv.add("/");
        for (Path root : writable) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            argv.add("--bind");
            argv.add(root.toString());
            argv.add(root.toString());
        }
        List<Path> maskedDirs = new ArrayList<>();
        for (Path secret : sensitiveReads) {
            if (Files.isDirectory(secret) && maskedDirs.stream().noneMatch(secret::startsWith)) {
                argv.add("--tmpfs");
                argv.add(secret.toString());
                argv.add("--remount-ro");
                argv.add(secret.toString());
                maskedDirs.add(secret);
            }
        }
        for (Path secret : sensitiveReads) {
            if (Files.isRegularFile(secret) && maskedDirs.stream().noneMatch(secret::startsWith)) {
                argv.add("--ro-bind");
                argv.add("/dev/null");
                argv.add(secret.toString());
            }
        }
        for (Path path : locked) {
            if (Files.exists(path)) {
                continue;
            }
            String name = path.getFileName() == null ? "" : path.getFileName().toString();
            if (("hooks".equals(name) || "info".equals(name) || ".pilot".equals(name)) && path.getParent() != null
                && Files.isDirectory(path.getParent())) {
                // .git/hooks、.git/info 或 .pilot 尚未创建时用只读空 tmpfs 占位，防止沙箱内新建恶意配置或 Git hook。
                argv.add("--tmpfs");
                argv.add(path.toString());
                argv.add("--remount-ro");
                argv.add(path.toString());
            } else if (("config".equals(name) || ".mcp.json".equals(name)) && path.getParent() != null
                && Files.isDirectory(path.getParent())) {
                // .git/config 或 .mcp.json 尚未创建时绑定只读 /dev/null 占位，阻止在沙箱内写入恶意配置。
                argv.add("--ro-bind");
                argv.add("/dev/null");
                argv.add(path.toString());
            }
        }
        for (Path path : locked) {
            if (Files.exists(path)) {
                argv.add("--ro-bind");
                argv.add(path.toString());
                argv.add(path.toString());
            }
        }
        if (!network) {
            argv.add("--unshare-net");
        }
        // 标准设备与伪终端设备（/dev/pts、/dev/ptmx）使用 --dev-bind 保留设备节点访问权限，避免 Linux 沙箱内 PTY 分配失败。
        for (String device : List.of("/dev/null", "/dev/zero", "/dev/urandom", "/dev/random", "/dev/tty", "/dev/pts",
            "/dev/ptmx")) {
            Path devicePath = Path.of(device);
            if (Files.exists(devicePath) && !Files.isSymbolicLink(devicePath)) {
                argv.add("--dev-bind");
                argv.add(device);
                argv.add(device);
            }
        }
        argv.add("--");
        argv.addAll(command);
        return argv;
    }

    static List<Path> writableRoots(Path workspace, Family family) {
        return writableRoots(workspace, family, List.of());
    }

    static List<Path> writableRoots(Path workspace, Family family, List<Path> extraWritable) {
        Path realWorkspace = real(workspace);
        Set<Path> roots = new LinkedHashSet<>(RealPaths.visible(realWorkspace, extraWritable, false));
        roots.add(real(Path.of(System.getProperty("java.io.tmpdir", "/tmp"))));
        roots.add(real(Path.of("/tmp")));
        if (family == Family.MAC) {
            roots.add(real(Path.of("/private/tmp")));
            roots.add(real(Path.of("/private/var/folders")));
            roots.add(real(Path.of("/var/folders")));
        }
        Path home = Path.of(System.getProperty("user.home", ""));
        if (!home.toString().isBlank()) {
            addBuildCacheRoots(roots, real(home), family);
        }
        return List.copyOf(roots);
    }

    private static void addBuildCacheRoots(Set<Path> roots, Path realHome, Family family) {
        for (String cache : CACHE_DIRS) {
            roots.add(real(realHome.resolve(cache)));
        }
        Path m2Repo = realHome.resolve(".m2").resolve("repository");
        if (Files.isSymbolicLink(m2Repo) || Files.exists(m2Repo)) {
            Path realRepo = real(m2Repo);
            if (!realRepo.startsWith(real(realHome.resolve(".m2")))) {
                roots.add(realRepo);
            }
        }
        if (family == Family.MAC) {
            for (String macCache : MAC_CACHE_DIRS) {
                roots.add(real(realHome.resolve(macCache)));
            }
        }
        if (family == Family.WINDOWS) {
            addWindowsAppDataCaches(roots, realHome);
        }
        for (String envKey : ENV_CACHE_KEYS) {
            addEnvCacheRoot(roots, System.getenv(envKey), realHome);
        }
    }

    private static void addWindowsAppDataCaches(Set<Path> roots, Path realHome) {
        String localAppData = System.getenv("LOCALAPPDATA");
        if (localAppData == null || localAppData.isBlank()) {
            return;
        }
        try {
            Path base = real(Path.of(localAppData.strip()));
            for (String sub : WINDOWS_LOCAL_APPDATA_CACHE_DIRS) {
                addEnvCacheRoot(roots, base.resolve(sub).toString(), realHome);
            }
        } catch (InvalidPathException e) {
            LOG.debug("跳过非法 LOCALAPPDATA 缓存路径 ({}): {}", localAppData, e.getMessage());
        }
    }

    private static void addEnvCacheRoot(Set<Path> roots, String rawPath, Path realHome) {
        if (rawPath == null || rawPath.isBlank()) {
            return;
        }
        Path candidate;
        try {
            candidate = real(Path.of(rawPath.strip()));
        } catch (InvalidPathException e) {
            LOG.debug("跳过非法构建缓存环境变量路径 ({}): {}", rawPath, e.getMessage());
            return;
        }
        if (candidate.getParent() == null || candidate.equals(realHome) || candidate.getNameCount() < 2
            || (Files.exists(candidate) && !Files.isDirectory(candidate))) {
            return;
        }
        for (String sensitive : SENSITIVE_HOME_SUBPATHS) {
            Path denied = real(realHome.resolve(sensitive));
            if (candidate.startsWith(denied) || denied.startsWith(candidate)) {
                return;
            }
        }
        roots.add(candidate);
    }

    static List<Path> protectedWrites(Path workspace) {
        return protectedWrites(workspace, List.of());
    }

    /** 每个可见根的 git 元数据（含 worktree commondir）、.pilot 目录与 .mcp.json 均保持只读。 */
    static List<Path> protectedWrites(Path workspace, List<Path> extraWritable) {
        List<Path> visible = RealPaths.visible(real(workspace), extraWritable, false);
        Set<Path> locked = new LinkedHashSet<>();
        for (Path path : visible) {
            Path git = path.resolve(".git");
            boolean handledGit = false;
            if (Files.isRegularFile(git)) {
                try {
                    String pointer = Files.readString(git, StandardCharsets.UTF_8).strip();
                    if (pointer.startsWith("gitdir:")) {
                        Path gitDir =
                            real(git.getParent().resolve(pointer.substring("gitdir:".length()).strip()).normalize());
                        addGitLocks(locked, gitDir);
                        Path commonDirFile = gitDir.resolve("commondir");
                        if (Files.isRegularFile(commonDirFile)) {
                            String commonRel = Files.readString(commonDirFile, StandardCharsets.UTF_8).strip();
                            if (!commonRel.isEmpty()) {
                                addGitLocks(locked, real(gitDir.resolve(commonRel).normalize()));
                            }
                        }
                        handledGit = true;
                    }
                } catch (IOException ignored) {
                    // Fall back to conventional .git paths if worktree metadata cannot be read.
                }
            }
            if (!handledGit) {
                addGitLocks(locked, git);
            }
            locked.add(path.resolve(".pilot"));
            locked.add(path.resolve(".mcp.json"));
        }
        return List.copyOf(locked);
    }

    /** 屏蔽宿主敏感凭据目录与 Pilot 自身敏感运行态文件，防止沙箱内脚本读盘窃取或读取桌面控制令牌。 */
    static List<Path> protectedReads(List<Path> writable) {
        Set<Path> candidates = new LinkedHashSet<>();
        String homeText = System.getProperty("user.home", "");
        if (!homeText.isBlank()) {
            Path home = real(Path.of(homeText));
            for (String sub : SENSITIVE_HOME_SUBPATHS) {
                candidates.add(real(home.resolve(sub)));
            }
        }
        Path dataDir = configuredDataDirectory();
        if (dataDir != null) {
            candidates.add(real(dataDir.resolve("run")));
            candidates.add(real(dataDir.resolve("pilot.db")));
            candidates.add(real(dataDir.resolve("pilot.db-wal")));
            candidates.add(real(dataDir.resolve("pilot.db-shm")));
        }
        candidates.addAll(desktopEndpointCandidates());
        candidates.addAll(REGISTERED_SENSITIVE_PATHS);
        List<Path> result = new ArrayList<>();
        for (Path candidate : candidates) {
            if (!overlapsWritable(candidate, writable)) {
                result.add(candidate);
            }
        }
        return List.copyOf(result);
    }

    private static boolean overlapsWritable(Path candidate, List<Path> workspaceRoots) {
        for (Path root : workspaceRoots) {
            if (root.startsWith(candidate) || candidate.startsWith(root)) {
                return true;
            }
        }
        return false;
    }

    private static List<Path> desktopEndpointCandidates() {
        Set<Path> files = new LinkedHashSet<>();
        String explicit = System.getenv("PILOT_DESKTOP_ENDPOINT");
        if (explicit != null && !explicit.isBlank()) {
            files.add(real(Path.of(explicit)));
        }
        String browserHome = System.getenv("PILOT_BROWSER_HOME");
        if (browserHome != null && !browserHome.isBlank()) {
            files.add(real(Path.of(browserHome).resolve("desktop-browser.json")));
        }
        String home = System.getProperty("user.home", "");
        if (!home.isBlank()) {
            files.add(real(Path.of(home).resolve(".pilot").resolve("run").resolve("desktop-browser.json")));
        }
        if (HostOs.isWindows()) {
            String localAppData = System.getenv("LOCALAPPDATA");
            if (localAppData != null && !localAppData.isBlank()) {
                files.add(real(Path.of(localAppData).resolve(PilotBrand.DATA_DIR_NAME).resolve("run")
                    .resolve("desktop-browser.json")));
            }
        }
        return List.copyOf(files);
    }

    private static void readDesktopPorts(Path endpoint, Set<Integer> out) {
        if (endpoint == null || !Files.isRegularFile(endpoint)) {
            return;
        }
        try {
            String json = Files.readString(endpoint, StandardCharsets.UTF_8);
            Matcher matcher = DESKTOP_PORT_JSON.matcher(json);
            while (matcher.find()) {
                int port = Integer.parseInt(matcher.group(1));
                if (port > 0 && port <= 65535) {
                    out.add(port);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Ignore unreadable or partially written endpoint files.
        }
    }

    private static void addGitLocks(Set<Path> locked, Path git) {
        locked.add(git.resolve("config"));
        locked.add(git.resolve("hooks"));
        locked.add(git.resolve("info"));
    }

    private static String label(String backend, boolean network) {
        return label(backend, network, false);
    }

    private static String label(String backend, boolean network, boolean readOnly) {
        return "隔离：已隔离，" + backend + "（" + (readOnly ? "工作区只读" : "工作区可写，构建缓存可写") + "，.git/.pilot 只读，敏感凭据拒读，网络"
            + (network ? "允许" : "关闭") + "）";
    }

    private static Path findBwrap(Path workspace) {
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) {
            return null;
        }
        Path root = workspace == null ? null : workspace.toAbsolutePath().normalize();
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isBlank()) {
                continue;
            }
            Path candidate = Path.of(dir).resolve("bwrap");
            if (!Files.isExecutable(candidate)) {
                continue;
            }
            Path resolved = real(candidate);
            if (root != null && resolved.startsWith(root)) {
                continue;
            }
            return resolved;
        }
        return null;
    }

    static Path profileDirectory() {
        String home = System.getProperty("user.home", "");
        if (!home.isBlank()) {
            return real(Path.of(home)).resolve(".pilot").resolve("sandbox-profiles");
        }
        String user = System.getProperty("user.name", "pilot");
        return real(PilotTemp.directory("sandbox-profiles-" + Integer.toUnsignedString(user.hashCode())));
    }

    static Path profileFile(String profile) throws IOException {
        Path dir = profileDirectory();
        Files.createDirectories(dir);
        pruneStaleProfilesLazily(dir);
        var privateDirectory = PosixFilePermissions.fromString("rwx------");
        var privateFile = PosixFilePermissions.fromString("rw-------");
        try {
            Files.setPosixFilePermissions(dir, privateDirectory);
        } catch (UnsupportedOperationException e) {
            LOG.debug("当前文件系统不支持 POSIX 权限设置 ({}): {}", dir, e.getMessage());
        }
        String unique =
            Long.toHexString(PROFILE_SEQ.incrementAndGet()) + "-" + UUID.randomUUID().toString().substring(0, 8);
        Path file = dir.resolve("pilot-seatbelt-" + profileHash(profile) + "-" + unique + ".sb");
        FileTrees.writeAtomic(file, profile);
        try {
            Files.setPosixFilePermissions(file, privateFile);
        } catch (UnsupportedOperationException e) {
            LOG.debug("当前文件系统不支持设置沙箱配置文件权限 ({}): {}", file, e.getMessage());
        }
        return file;
    }

    /** 删除单次调用生成的临时 Seatbelt 配置文件（仅限 {@code .sb} 普通文件，安全幂等）。 */
    public static void deleteProfileFile(Path file) {
        if (file == null || file.getFileName() == null || !file.getFileName().toString().endsWith(".sb")) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            LOG.debug("清理临时 Seatbelt 配置文件失败 ({}): {}", file, e.getMessage());
        }
    }

    /** 清理 {@code ~/.pilot/sandbox-profiles/} 下超过 1 小时的陈旧 {@code .sb} 配置文件。 */
    public static int pruneStaleProfiles() {
        return pruneStaleProfiles(profileDirectory(), Instant.now().minus(STALE_PROFILE_AGE));
    }

    static int pruneStaleProfiles(Path dir, Instant cutoff) {
        if (dir == null || cutoff == null || !Files.isDirectory(dir)) {
            return 0;
        }
        int removed = 0;
        try (Stream<Path> stream = Files.list(dir)) {
            List<Path> candidates = stream.filter(Files::isRegularFile)
                .filter(p -> p.getFileName() != null && p.getFileName().toString().endsWith(".sb")).toList();
            for (Path candidate : candidates) {
                try {
                    if (Files.getLastModifiedTime(candidate).toInstant().isBefore(cutoff)
                        && Files.deleteIfExists(candidate)) {
                        removed++;
                    }
                } catch (IOException e) {
                    LOG.debug("删除陈旧 Seatbelt 配置文件失败 ({}): {}", candidate, e.getMessage());
                }
            }
        } catch (IOException e) {
            LOG.debug("扫描 Seatbelt 配置目录失败 ({}): {}", dir, e.getMessage());
        }
        return removed;
    }

    private static void pruneStaleProfilesLazily(Path dir) {
        long now = System.currentTimeMillis();
        long last = LAST_PROFILE_PRUNE_MS.get();
        if (last != 0L && now - last < PRUNE_INTERVAL_MS) {
            return;
        }
        if (LAST_PROFILE_PRUNE_MS.compareAndSet(last, now)) {
            pruneStaleProfiles(dir, Instant.now().minus(STALE_PROFILE_AGE));
        }
    }

    private static String profileHash(String profile) {
        return Sha256.hex(profile).substring(0, 16);
    }

    static Path real(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        try {
            if (Files.exists(absolute)) {
                return absolute.toRealPath();
            }
            Path parent = absolute.getParent();
            if (parent != null && Files.exists(parent)) {
                return parent.toRealPath().resolve(absolute.getFileName());
            }
        } catch (IOException ignored) {
            // 解析不了就用绝对路径，Seatbelt 会按这个路径匹配
        }
        return absolute;
    }

    private static String escape(Path path) {
        return escapeRawPath(path.toString());
    }

    static String escapeRawPath(String raw) {
        StringBuilder out = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch < 0x20 || ch == 0x7F) {
                throw new IllegalArgumentException("Seatbelt 路径包含非法控制字符，拒绝生成沙箱配置");
            }
            if (ch == '\\' || ch == '"') {
                out.append('\\').append(ch);
            } else {
                out.append(ch);
            }
        }
        return out.toString();
    }
}
