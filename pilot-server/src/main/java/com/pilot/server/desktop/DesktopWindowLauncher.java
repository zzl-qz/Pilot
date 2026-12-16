package com.pilot.server.desktop;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.util.HostOs;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;
import com.pilot.server.browser.BrowserHome;
import com.pilot.server.browser.BrowserRuntime;
import com.pilot.server.runtime.SourceLayout;
import com.pilot.server.security.LocalControlGuard;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 服务起来后打开桌面窗口（Electron），浏览器访问同一个端口仍然是同一个 Web 工作台。
 * 桌面壳没装时交给 {@link DesktopShellInstaller} 后台安装，装好自动开窗。
 *
 * <p>官方启动脚本、打包后的 jar、IDE / spring-boot:run 走同一条开窗链路，
 * 不再按 code source 路径区分；只有确实没有图形桌面会话时才明确降级到 Web 工作台。
 */
@Component
@Slf4j
public class DesktopWindowLauncher {
    private static final String RUNTIME_AUTO = "auto";
    private static final String RUNTIME_TAURI = "tauri";
    private static final String RUNTIME_ELECTRON = "electron";
    private static final Pattern PID = Pattern.compile("\"pid\"\\s*:\\s*(\\d+)");
    private static final Pattern CONTROL_PORT = Pattern.compile("\"controlPort\"\\s*:\\s*(\\d+)");
    private static final Pattern TOKEN = Pattern.compile("\"token\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern START_MILLIS = Pattern.compile("\"startMillis\"\\s*:\\s*(\\d+)");
    /** 墙钟在两个进程里可能略有偏差，但足够区分系统复用 PID 后的另一个进程。 */
    private static final long START_TOLERANCE_MILLIS = 10_000L;
    private static final Duration WINDOW_TIMEOUT = Duration.ofSeconds(20);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @FunctionalInterface
    interface BrandHostRunner {
        Path run(Path root, Path electron, Path logFile) throws IOException;
    }

    @FunctionalInterface
    interface ProcessStarter {
        Process start(ProcessBuilder builder) throws IOException;
    }

    private final Environment environment;
    private final DesktopShellInstaller installer;
    private final BrowserHome browserHome;
    private final LocalControlGuard localControlGuard;
    private final Set<Process> launchedProcesses = ConcurrentHashMap.newKeySet();

    @Autowired
    public DesktopWindowLauncher(Environment environment, DesktopShellInstaller installer, BrowserHome browserHome,
        LocalControlGuard localControlGuard) {
        this.environment = environment;
        this.installer = installer;
        this.browserHome = browserHome;
        this.localControlGuard = localControlGuard;
    }

    DesktopWindowLauncher(Environment environment, DesktopShellInstaller installer, BrowserHome browserHome) {
        this(environment, installer, browserHome, null);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void open() {
        if (!environment.getProperty("pilot.desktop.launch", Boolean.class, true)) {
            log.info("桌面启动诊断：已关闭（pilot.desktop.launch=false）；当前服务不会自动启动 Electron");
            return;
        }
        log.info("桌面启动诊断：已启用，系统={} {}，服务端口={}", System.getProperty("os.name", "unknown"),
            System.getProperty("os.arch", "unknown"), port());
        report(launch());
    }

    private void report(LaunchResult result) {
        if (result.started()) {
            log.info("已打开桌面窗口 {}", result.message());
        } else {
            log.info("{}", result.message());
        }
    }

    /** 后台装完桌面壳之后再走一遍完整检查（可能期间已经有人开过窗口）。 */
    private void launchAfterInstall() {
        report(launch());
    }

    /** 服务启动时打开桌面窗口。窗口已经在就不再开第二个。 */
    public LaunchResult launch() {
        return launch(BrowserRuntime::desktopAvailable);
    }

    /** 桌面会话能力可注入，便于在没有图形会话的平台上做单元测试。 */
    LaunchResult launch(BooleanSupplier desktopAvailable) {
        return launch(desktopAvailable, repositoryRoot(), ProcessBuilder::start);
    }

    LaunchResult launch(BooleanSupplier desktopAvailable, Path root, ProcessStarter starter) {
        Path logFile = browserHome.directory().resolve("desktop-launch.log");
        try {
            if (root == null) {
                return LaunchResult.unavailable("没有找到 Pilot 源码目录，桌面窗口不可用；可访问 " + webUrl() + " 使用 Web 工作台。");
            }
            if (!desktopAvailable.getAsBoolean()) {
                return LaunchResult.unavailable("当前没有可用的图形桌面，桌面窗口无法打开；请访问 " + webUrl() + " 使用 Web 工作台。");
            }
            if (alreadyOpen(browserHome.desktopEndpoint())) {
                return LaunchResult.already("桌面窗口已经在运行，请切换到那个窗口使用内置浏览器。");
            }
            Files.createDirectories(logFile.getParent());
            if (!Files.exists(logFile)) {
                Files.createFile(logFile);
            }
            String url = webUrl();
            String runtimeMode = desktopRuntimeMode(environment);
            if (!RUNTIME_ELECTRON.equals(runtimeMode)) {
                Optional<Path> tauri = findTauriBinary(root);
                if (tauri.isPresent()) {
                    ProcessBuilder builder = buildDesktopProcess(List.of(tauri.get().toString(), "--url", url), root,
                        url, logFile, false);
                    return startProcess(builder, starter, logFile, url, "Tauri");
                }
                if (RUNTIME_TAURI.equals(runtimeMode)) {
                    return LaunchResult.unavailable(
                        "已配置 pilot.desktop.runtime=tauri，但未找到轻量原生桌面壳（pilot-desktop-tauri）；可访问 " + url
                            + " 使用 Web 工作台。");
                }
            }
            Path electron = electronBinary(root);
            if (!Files.isExecutable(electron)) {
                String pending = installer.ensureInstalled(root, browserHome.directory(), this::launchAfterInstall);
                if (pending != null) {
                    return LaunchResult.installing(pending);
                }
                electron = electronBinary(root);
            }
            electron = prepareDesktopBinary(root, electron, logFile);
            Path desktopDir = root.resolve("pilot-desktop");
            ProcessBuilder builder =
                buildDesktopProcess(List.of(electron.toString(), desktopDir.toString()), desktopDir, url, logFile, true);
            return startProcess(builder, starter, logFile, url, "Electron");
        } catch (IOException e) {
            return LaunchResult
                .failed("桌面窗口没有打开：" + e.getMessage() + "；请访问 " + webUrl() + " 使用 Web 工作台，或查看 " + logFile + "。");
        }
    }

    private LaunchResult startProcess(ProcessBuilder builder, ProcessStarter starter, Path logFile, String url,
        String runtimeLabel) throws IOException {
        Process process = starter.start(builder);
        launchedProcesses.add(process);
        process.onExit().thenRun(() -> launchedProcesses.remove(process));
        watchWindow(process, logFile, url);
        return LaunchResult.started("正在打开桌面窗口（" + runtimeLabel + "）；Web 工作台同样可用：" + url + "。");
    }

    private ProcessBuilder buildDesktopProcess(List<String> command, Path workDir, String url, Path logFile,
        boolean electronMode) {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(workDir.toFile());
        Map<String, String> env = builder.environment();
        env.put("PILOT_URL", url);
        if (localControlGuard != null && localControlGuard.enabled()) {
            env.put(LocalControlGuard.ENV_NAME, localControlGuard.token());
        }
        env.put("PILOT_BROWSER_HOME", browserHome.directory().toString());
        env.put("PILOT_DESKTOP_ENDPOINT", browserHome.desktopEndpoint().toString());
        if (electronMode) {
            env.remove("ELECTRON_RUN_AS_NODE");
            applyCdpEnvironment(env, environment);
        }
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
        return builder;
    }

    @PreDestroy
    public void destroy() {
        for (Process process : launchedProcesses) {
            ProcessSupport.terminateGracefully(process, Duration.ofSeconds(2));
        }
        launchedProcesses.clear();
    }

    private String webUrl() {
        return "http://127.0.0.1:" + port();
    }

    /** 不阻塞服务启动：后台确认窗口真的就绪，失败时给出明确原因和可用的替代操作。 */
    private void watchWindow(Process process, Path logFile, String url) {
        Thread thread = new Thread(() -> {
            long deadline = System.nanoTime() + WINDOW_TIMEOUT.toNanos();
            try {
                while (System.nanoTime() < deadline) {
                    if (alreadyOpen(browserHome.desktopEndpoint())) {
                        return;
                    }
                    if (!process.isAlive()) {
                        log.warn("桌面窗口进程已退出（退出码 {}），请查看 {}；可访问 {} 使用 Web 工作台。", process.exitValue(), logFile, url);
                        return;
                    }
                    Thread.sleep(200);
                }
                log.warn("桌面窗口在 {} 秒内没有就绪，请查看 {}；可访问 {} 使用 Web 工作台。", WINDOW_TIMEOUT.toSeconds(), logFile, url);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "pilot-desktop-window-check");
        thread.setDaemon(true);
        thread.start();
    }

    public record LaunchResult(String status, String message) {
        public boolean started() {
            return "started".equals(status);
        }

        static LaunchResult started(String message) { return new LaunchResult("started", message); }
        static LaunchResult already(String message) { return new LaunchResult("already", message); }
        static LaunchResult unavailable(String message) { return new LaunchResult("unavailable", message); }
        /** 桌面壳缺失且已触发后台安装：窗口还没开，但也不是失败。 */
        static LaunchResult installing(String message) { return new LaunchResult("installing", message); }
        static LaunchResult failed(String message) { return new LaunchResult("failed", message); }
    }

    private String port() {
        return environment.getProperty("local.server.port", environment.getProperty("server.port", "9999"));
    }

    /**
     * 为由 Pilot 自身拉起的桌面壳启用仅限回环（127.0.0.1）的 CDP 端口，使内置浏览器与智能体实时同步；
     * 若用户通过 {@code pilot.desktop.cdp.enabled=false} 或 {@code PILOT_DESKTOP_DISABLE_CDP=1} 显式禁用，则保持关闭。
     */
    static void applyCdpEnvironment(Map<String, String> processEnv, Environment springEnv) {
        if ("1".equals(processEnv.get("PILOT_DESKTOP_DISABLE_CDP"))) {
            return;
        }
        boolean enabled = springEnv == null || springEnv.getProperty("pilot.desktop.cdp.enabled", Boolean.class, true);
        if (enabled) {
            processEnv.put("PILOT_DESKTOP_ENABLE_CDP", "1");
        }
    }

    static Path repositoryRoot() {
        Path source = SourceLayout.desktopRoot(SourceLayout.workingDirectory());
        if (source != null) {
            return source;
        }
        try {
            CodeSource codeSource = DesktopWindowLauncher.class.getProtectionDomain().getCodeSource();
            if (codeSource == null || codeSource.getLocation() == null) {
                return null;
            }
            Path byUrl = bundledRootFromUrl(codeSource.getLocation().toString());
            if (byUrl != null) {
                return byUrl;
            }
            return bundledRoot(Path.of(codeSource.getLocation().toURI()));
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Spring Boot 胖 jar 的 code source 可能是 {@code jar:file:...!/BOOT-INF/classes!/} 或 {@code jar:nested:/...}。 */
    static Path bundledRootFromUrl(String location) {
        if (location == null) {
            return null;
        }
        int jarEnd = location.indexOf(".jar");
        if (jarEnd < 0) {
            return null;
        }
        String filePart = location.substring(0, jarEnd + 4);
        for (String prefix : List.of("file:", "nested:", "jar:")) {
            int marker = filePart.lastIndexOf(prefix);
            if (marker >= 0) {
                filePart = filePart.substring(marker + prefix.length());
                break;
            }
        }
        if (filePart.matches("^/[A-Za-z]:.*")) {
            filePart = filePart.substring(1);
        }
        try {
            return bundledRoot(Path.of(filePart));
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 发行包布局：{@code app/pilot-server.jar} 与 {@code app/pilot-desktop/} 同级。
     * 源码布局找不到时（从 bundle 启动），按 jar 所在目录识别，桌面窗口才不会静默不打开。
     */
    static Path bundledRoot(Path codeLocation) {
        if (codeLocation == null) {
            return null;
        }
        Path appDir = Files.isRegularFile(codeLocation) ? codeLocation.getParent() : codeLocation;
        if (appDir == null) {
            return null;
        }
        boolean hasDesktop = Files.isDirectory(appDir.resolve("pilot-desktop"))
            || Files.isDirectory(appDir.resolve("pilot-desktop-tauri"));
        return hasDesktop && Files.isRegularFile(appDir.resolve("pilot-server.jar")) ? appDir : null;
    }

    static String desktopRuntimeMode(Environment env) {
        String raw = env == null ? RUNTIME_AUTO
            : env.getProperty("pilot.desktop.runtime", RUNTIME_AUTO).trim().toLowerCase(Locale.ROOT);
        return RUNTIME_TAURI.equals(raw) || RUNTIME_ELECTRON.equals(raw) ? raw : RUNTIME_AUTO;
    }

    static Optional<Path> findTauriBinary(Path root) {
        return findTauriBinary(root, HostOs.name());
    }

    static Optional<Path> findTauriBinary(Path root, String osName) {
        if (root == null) {
            return Optional.empty();
        }
        Path base = root.resolve("pilot-desktop-tauri");
        List<String> relPaths;
        if (HostOs.isWindows(osName)) {
            relPaths = List.of("pilot-desktop-tauri.exe", "bin/pilot-desktop-tauri.exe",
                "src-tauri/target/release/pilot-desktop-tauri.exe");
        } else if (HostOs.isMac(osName)) {
            relPaths = List.of("Pilot.app/Contents/MacOS/pilot-desktop-tauri", "Pilot.app/Contents/MacOS/Pilot",
                "pilot-desktop-tauri",
                "src-tauri/target/release/bundle/macos/Pilot.app/Contents/MacOS/pilot-desktop-tauri",
                "src-tauri/target/release/pilot-desktop-tauri");
        } else {
            relPaths = List.of("pilot-desktop-tauri", "bin/pilot-desktop-tauri",
                "src-tauri/target/release/pilot-desktop-tauri");
        }
        return relPaths.stream().map(base::resolve).filter(p -> Files.isRegularFile(p) && Files.isExecutable(p))
            .findFirst();
    }

    static Path electronBinary(Path root) {
        return electronBinaryFromDesktop(root.resolve("pilot-desktop"), HostOs.name());
    }

    static Path electronBinaryFromDesktop(Path desktopDir, String osName) {
        Path dist = desktopDir.resolve("node_modules").resolve("electron").resolve("dist");
        if (HostOs.isMac(osName)) {
            return dist.resolve("Electron.app").resolve("Contents").resolve("MacOS").resolve("Electron");
        }
        if (HostOs.isWindows(osName)) {
            return dist.resolve("electron.exe");
        }
        return dist.resolve("electron");
    }

    /**
     * 优先执行只读缓存指纹校验（与 {@code pilot-desktop/brand-host.mjs} 完全对齐），
     * 命中时直接毫秒级复用已有品牌壳、跳过同步 Node 子进程；仅在产物缺失、版本变更或校验失败时
     * 回退使用 Electron 自带的 Node 运行 {@code brand-host.mjs}。
     */
    static Path prepareDesktopBinary(Path root, Path electron, Path logFile) throws IOException {
        return prepareDesktopBinary(root, electron, logFile, HostOs.name(), DesktopWindowLauncher::runBrandHost);
    }

    static Path prepareDesktopBinary(Path root, Path electron, Path logFile, String osName, BrandHostRunner runner)
        throws IOException {
        if (!HostOs.isMac(osName) && !HostOs.isWindows(osName)) {
            return electron;
        }
        Optional<Path> cached = findCachedDesktopBinary(root, osName);
        if (cached.isPresent()) {
            log.debug("命中 Pilot 开发壳缓存，跳过 brand-host 子进程：{}", cached.get());
            return cached.get();
        }
        return runner.run(root, electron, logFile);
    }

    /**
     * 严格只读核验 {@code brand-host.mjs} 产出的品牌壳缓存：任何文件缺失、不可执行、指纹不符或
     * 标记损坏均返回空并交由 {@code brand-host.mjs} 唯一写者重建。
     */
    static Optional<Path> findCachedDesktopBinary(Path root, String osName) {
        if (root == null || (!HostOs.isMac(osName) && !HostOs.isWindows(osName))) {
            return Optional.empty();
        }
        Path rawDesktop = root.resolve("pilot-desktop");
        if (!Files.isRegularFile(rawDesktop.resolve("brand-host.mjs"))) {
            return Optional.empty();
        }
        try {
            // 对齐 Node ESM import.meta.url 的 realpath 解析（如 macOS /var -> /private/var）
            Path desktopDir = rawDesktop.toRealPath();
            Path sourceBinary = electronBinaryFromDesktop(desktopDir, osName);
            if (!Files.isRegularFile(sourceBinary)) {
                return Optional.empty();
            }
            if (HostOs.isMac(osName)) {
                return findCachedMacBinary(desktopDir, sourceBinary);
            }
            return findCachedWindowsBinary(desktopDir, sourceBinary);
        } catch (IOException | RuntimeException e) {
            log.debug("读取 Pilot 开发壳缓存校验未命中，将回退执行 brand-host.mjs：{}", e.getMessage());
            return Optional.empty();
        }
    }

    private static Optional<Path> findCachedMacBinary(Path desktopDir, Path sourceBinary) throws IOException {
        Path script = desktopDir.resolve("brand-host.mjs");
        Path electronPackage = desktopDir.resolve("node_modules").resolve("electron").resolve("package.json");
        Path sourceApp = sourceBinary.getParent().getParent().getParent();
        if (sourceApp == null) {
            return Optional.empty();
        }
        Path infoPlist = sourceApp.resolve("Contents").resolve("Info.plist");
        Path icon = desktopDir.resolve("assets").resolve("icon.png");
        if (!Files.isRegularFile(script) || !Files.isRegularFile(electronPackage) || !Files.isRegularFile(infoPlist)
            || !Files.isRegularFile(icon)) {
            return Optional.empty();
        }
        MessageDigest digest = Sha256.newDigest();
        for (Path input : List.of(script, electronPackage, infoPlist, icon)) {
            Sha256.update(digest, input);
        }
        digest.update(formatJsNumber(mtimeMs(sourceBinary)).getBytes(StandardCharsets.UTF_8));
        String fingerprint = Sha256.finishHex(digest).substring(0, 20);

        Path destination = desktopDir.resolve("out/dev-host").resolve(fingerprint);
        Path binary = destination.resolve("Pilot.app/Contents/MacOS/Pilot");
        Path readyFile = destination.resolve("ready.json");
        if (!Files.isRegularFile(binary) || !Files.isExecutable(binary) || !Files.isRegularFile(readyFile)) {
            return Optional.empty();
        }
        JsonNode ready = JSON.readTree(Files.readString(readyFile, StandardCharsets.UTF_8));
        return ready.isObject() && fingerprint.equals(ready.path("fingerprint").asString("")) ? Optional.of(binary)
            : Optional.empty();
    }

    private static Optional<Path> findCachedWindowsBinary(Path desktopDir, Path sourceBinary) throws IOException {
        Path icon = desktopDir.resolve("assets").resolve("icon.ico");
        if (!Files.exists(icon)) {
            return Files.isExecutable(sourceBinary) ? Optional.of(sourceBinary) : Optional.empty();
        }
        if (!Files.isRegularFile(icon)) {
            return Optional.empty();
        }
        Path target = sourceBinary.getParent().resolve("Pilot.exe");
        Path marker = sourceBinary.getParent().resolve("Pilot.exe.icon.json");
        if (!Files.isRegularFile(target) || !Files.isExecutable(target) || !Files.isRegularFile(marker)) {
            return Optional.empty();
        }
        String iconHash = Sha256.hex(icon);
        double sourceMtime = mtimeMs(sourceBinary);
        JsonNode cached = JSON.readTree(Files.readString(marker, StandardCharsets.UTF_8));
        if (!cached.isObject() || !iconHash.equals(cached.path("iconHash").asString(""))
            || !cached.path("sourceMtime").isNumber()
            || Double.compare(cached.path("sourceMtime").asDouble(), sourceMtime) != 0) {
            return Optional.empty();
        }
        return Optional.of(target);
    }

    /** 与 Node.js {@code fs.statSync(file).mtimeMs} 一致的 IEEE-754 双精度毫秒时间戳。 */
    static double mtimeMs(Path file) throws IOException {
        Instant modified = Files.getLastModifiedTime(file).toInstant();
        return modified.getEpochSecond() * 1000.0 + modified.getNano() / 1_000_000.0;
    }

    /** 对齐 ECMAScript {@code String(number)} 在时间戳区间内的非科学计数法无尾零十进制格式。 */
    static String formatJsNumber(double value) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("非有限时间戳数值：" + value);
        }
        if (value == 0.0) {
            return "0";
        }
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    /** 使用 Electron 自带的 Node 准备开发壳，IDEA 不需要额外配置 node 的 PATH。 */
    private static Path runBrandHost(Path root, Path electron, Path logFile) throws IOException {
        ProcessBuilder prepare =
            new ProcessBuilder(electron.toString(), root.resolve("pilot-desktop").resolve("brand-host.mjs").toString());
        prepare.directory(root.resolve("pilot-desktop").toFile());
        prepare.environment().put("ELECTRON_RUN_AS_NODE", "1");
        prepare.redirectError(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
        Process process = prepare.start();
        try {
            if (!process.waitFor(90, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("准备 Pilot 开发壳超时，请查看 " + logFile);
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            Checks.isTrue(process.exitValue() == 0 && !output.isEmpty(),
                () -> new IOException("准备 Pilot 开发壳失败，请查看 " + logFile));
            Path binary = Path.of(output);
            Checks.isTrue(Files.isExecutable(binary), () -> new IOException("Pilot 开发壳不可执行：" + binary));
            return binary;
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
            throw new IOException("准备 Pilot 开发壳被中断", e);
        }
    }

    static boolean alreadyOpen(Path file) {
        return alreadyOpen(file, pid -> ProcessHandle.of(pid).filter(ProcessHandle::isAlive)
            .flatMap(handle -> handle.info().command()).orElse(null));
    }

    /**
     * 残留端点不能再只凭「PID 还活着」判定：Windows 上 PID 可能被系统复用给 conhost 等无关进程。
     * 端点必须完整、进程必须是桌面壳，且新格式记录的启动时间要与进程一致。
     */
    static boolean alreadyOpen(Path file, LongFunction<String> commandOf) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try {
            String json = Files.readString(file);
            Matcher matcher = PID.matcher(json);
            if (!matcher.find()) {
                return discardAndFalse(file);
            }
            long pid = Long.parseLong(matcher.group(1));
            Optional<ProcessHandle> handle = ProcessHandle.of(pid);
            if (handle.isEmpty() || !handle.get().isAlive()) {
                return discardAndFalse(file);
            }
            String command = commandOf.apply(pid);
            if (command != null && !isDesktopShell(command)) {
                return discardAndFalse(file);
            }
            if (!CONTROL_PORT.matcher(json).find() || !TOKEN.matcher(json).find()) {
                return discardAndFalse(file);
            }
            Matcher start = START_MILLIS.matcher(json);
            if (start.find()) {
                Optional<Instant> actual = handle.get().info().startInstant();
                if (actual.isPresent() && Math
                    .abs(actual.get().toEpochMilli() - Long.parseLong(start.group(1))) > START_TOLERANCE_MILLIS) {
                    return discardAndFalse(file);
                }
            }
            return true;
        } catch (IOException | NumberFormatException e) {
            return false;
        }
    }

    /** 统一按路径分隔符归一，Windows / macOS / Linux 的桌面壳可执行文件都能识别。 */
    static boolean isDesktopShell(String command) {
        String name = command.toLowerCase(Locale.ROOT).replace('\\', '/');
        return name.contains("electron") || name.contains("pilot.app") || name.endsWith("/pilot")
            || name.contains("pilot.exe") || name.contains("pilot-desktop-tauri");
    }

    private static boolean discardAndFalse(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // 只读或并发写入时保留即可，下次启动会再校验一次
        }
        return false;
    }
}
