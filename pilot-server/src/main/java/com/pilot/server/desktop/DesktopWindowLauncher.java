package com.pilot.server.desktop;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.LongFunction;
import java.util.regex.Pattern;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.browser.BrowserHome;
import com.pilot.server.browser.BrowserRuntime;
import com.pilot.server.desktop.DesktopEndpointClient.SyncOutcome;
import com.pilot.server.runtime.SourceLayout;
import com.pilot.server.security.LocalControlGuard;

import lombok.extern.slf4j.Slf4j;

/**
 * 原生桌面窗口启动器（Tauri v2）：服务就绪后自动定位跨平台桌面可执行文件并拉起窗口，
 * 无图形桌面会话或未构建原生壳时给出明确指引并平滑降级到 Web 工作台。
 */
@Component
@Slf4j
public class DesktopWindowLauncher {

    private static final Duration WINDOW_TIMEOUT = Duration.ofSeconds(20); // 后台等待窗口就绪的最大时长
    private static final Pattern WINDOWS_DRIVE_PREFIX = Pattern.compile("^/[A-Za-z]:.*"); // jar URL 中的 /C:/ 前缀
    static final String BUILD_HINT = "node pilot-desktop-tauri/scripts/build-tauri-desktop.mjs --release";

    private final Environment environment; // Spring 运行环境（读取端口与启动开关）
    private final BrowserHome browserHome; // 桌面日志与端点文件目录
    private final LocalControlGuard localControlGuard; // 本地控制面令牌守卫（可选）
    private final Set<Process> launchedProcesses = ConcurrentHashMap.newKeySet(); // 本服务拉起的桌面子进程集合

    @FunctionalInterface
    interface ProcessStarter {
        Process start(ProcessBuilder builder) throws IOException;
    }

    public record LaunchResult(String status, String message) {
        public boolean started() {
            return "started".equals(status);
        }

        static LaunchResult started(String message) {
            return new LaunchResult("started", message);
        }

        static LaunchResult already(String message) {
            return new LaunchResult("already", message);
        }

        static LaunchResult unavailable(String message) {
            return new LaunchResult("unavailable", message);
        }

        static LaunchResult failed(String message) {
            return new LaunchResult("failed", message);
        }
    }

    @Autowired
    public DesktopWindowLauncher(Environment environment, BrowserHome browserHome,
        LocalControlGuard localControlGuard) {
        this.environment = Checks.isNotNull(environment, "Environment 不能为空");
        this.browserHome = Checks.isNotNull(browserHome, "BrowserHome 不能为空");
        this.localControlGuard = localControlGuard;
    }

    DesktopWindowLauncher(Environment environment, BrowserHome browserHome) {
        this(environment, browserHome, null);
    }

    /** 是否随服务一起打开桌面窗口，由启动配置决定。 */
    @EventListener(ApplicationReadyEvent.class)
    public void open() {
        if (!environment.getProperty("pilot.desktop.launch", Boolean.class, true)) {
            log.info("桌面启动诊断：已关闭（pilot.desktop.launch=false）；当前服务不会自动启动 Tauri 桌面窗口");
            return;
        }
        log.info("桌面启动诊断：已启用（Tauri），系统={} {}，服务端口={}", System.getProperty("os.name", "unknown"),
            System.getProperty("os.arch", "unknown"), port());
        report(launch());
    }

    /** 服务启动时打开桌面窗口；若已有运行中的窗口则不再重复拉起。 */
    public LaunchResult launch() {
        return launch(BrowserRuntime::desktopAvailable);
    }

    /** 允许注入图形桌面能力检测，便于在无图形会话环境下进行单元测试。 */
    LaunchResult launch(BooleanSupplier desktopAvailable) {
        return launch(desktopAvailable, repositoryRoot(), ProcessBuilder::start);
    }

    /** 能复用已有窗口就不再开一个，启动不了时把可直接访问的网页地址给用户。 */
    LaunchResult launch(BooleanSupplier desktopAvailable, Path root, ProcessStarter starter) {
        Path logFile = browserHome.directory().resolve("desktop-launch.log");
        try {
            if (root == null) {
                return LaunchResult.unavailable("没有找到 Pilot 桌面目录，桌面窗口不可用；可访问 " + webUrl() + " 使用 Web 工作台。");
            }
            if (!desktopAvailable.getAsBoolean()) {
                return LaunchResult.unavailable("当前没有可用的图形桌面，桌面窗口无法打开；请访问 " + webUrl() + " 使用 Web 工作台。");
            }
            if (alreadyOpen(browserHome.desktopEndpoint())) {
                return alreadyOpenResult(browserHome.desktopEndpoint());
            }

            // 准备启动日志与跨平台 Tauri 二进制文件
            Files.createDirectories(logFile.getParent());
            if (!Files.exists(logFile)) {
                Files.createFile(logFile);
            }
            String url = webUrl();
            Optional<Path> tauri = findTauriBinary(root);
            if (tauri.isEmpty()) {
                return LaunchResult.unavailable(
                    "未找到 Tauri 桌面可执行文件（pilot-desktop-tauri）；可执行 `" + BUILD_HINT + "` 构建，或直接访问 " + url + " 使用 Web 工作台。");
            }
            ProcessBuilder builder =
                buildDesktopProcess(List.of(tauri.get().toString(), "--url", url), root, url, logFile);
            return startProcess(builder, starter, logFile, url);
        } catch (IOException e) {
            return LaunchResult
                .failed("桌面窗口没有打开：" + e.getMessage() + "；请访问 " + webUrl() + " 使用 Web 工作台，或查看 " + logFile + "。");
        }
    }

    /** 服务关闭时只结束本次启动并且还没退出的桌面进程。 */
    @PreDestroy
    public void destroy() {
        for (Process process : launchedProcesses) {
            ProcessSupport.terminateGracefully(process, Duration.ofSeconds(2));
        }
        launchedProcesses.clear();
    }

    /** 服务端重启且桌面壳仍在运行时，通过本地控制口推送新控制面令牌，避免旧 Cookie 导致 403。 */
    boolean syncRunningWindowAuth(Path endpointFile) {
        return DesktopEndpointClient.syncRunningWindow(endpointFile, webUrl(), localControlGuard) == SyncOutcome.SYNCED;
    }

    /** 另一个端口可能属于另一套服务，不能把当前令牌写进它的窗口。 */
    LaunchResult alreadyOpenResult(Path endpointFile) {
        SyncOutcome outcome = DesktopEndpointClient.syncRunningWindow(endpointFile, webUrl(), localControlGuard);
        if (outcome == SyncOutcome.SYNCED) {
            return LaunchResult.already("桌面窗口已经在运行，已同步最新工作台令牌并切换到该窗口。");
        }
        if (outcome == SyncOutcome.ORIGIN_MISMATCH) {
            return LaunchResult.already("检测到另一个端口的桌面窗口正在运行，未覆盖其会话令牌；请访问 " + webUrl() + " 使用当前工作台，或关闭旧桌面窗口后重试。");
        }
        return LaunchResult.already("桌面窗口已在运行，但未能自动同步最新工作台令牌；若写操作提示 403，请重启桌面窗口或直接访问 " + webUrl() + "。");
    }

    /** 源码启动从工作目录找桌面程序，安装包启动从服务所在位置找。 */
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
            // 打包后类可能在嵌套的 jar 里，先尝试找出磁盘上的外层文件。
            Path byUrl = bundledRootFromUrl(codeSource.getLocation().toString());
            if (byUrl != null) {
                return byUrl;
            }
            return bundledRoot(Path.of(codeSource.getLocation().toURI()));
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 解析 Spring Boot 胖 jar 的 {@code jar:file:...!/BOOT-INF/classes!/} 或 {@code jar:nested:/...} 定位发行目录。 */
    static Path bundledRootFromUrl(String location) {
        if (location == null) {
            return null;
        }
        // 只保留外层 jar 的路径，后面的包内目录在磁盘上找不到。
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
        // Windows 盘符前的斜杠属于 URL 写法，交给 Path 前要去掉。
        if (WINDOWS_DRIVE_PREFIX.matcher(filePart).matches()) {
            filePart = filePart.substring(1);
        }
        try {
            return bundledRoot(Path.of(filePart));
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 识别发行包布局：{@code app/pilot-server.jar} 与 {@code app/pilot-desktop-tauri/} 同级。 */
    static Path bundledRoot(Path codeLocation) {
        if (codeLocation == null) {
            return null;
        }
        Path appDir = Files.isRegularFile(codeLocation) ? codeLocation.getParent() : codeLocation;
        if (appDir == null) {
            return null;
        }
        return Files.isDirectory(appDir.resolve("pilot-desktop-tauri"))
            && Files.isRegularFile(appDir.resolve("pilot-server.jar")) ? appDir : null;
    }

    static Optional<Path> findTauriBinary(Path root) {
        return findTauriBinary(root, HostOs.name());
    }

    /** 同时支持安装包里的桌面程序和从源码编出来的版本。 */
    static Optional<Path> findTauriBinary(Path root, String osName) {
        if (root == null) {
            return Optional.empty();
        }
        Path base = root.resolve("pilot-desktop-tauri");
        List<String> relPaths;
        // Windows 要找 exe，macOS 还要进应用包里找真正的启动文件。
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
        // 按优先级取第一个能执行的文件，只有同名目录不算。
        return relPaths.stream().map(base::resolve).filter(p -> Files.isRegularFile(p) && Files.isExecutable(p))
            .findFirst();
    }

    static boolean alreadyOpen(Path file) {
        return DesktopEndpointClient.alreadyOpen(file);
    }

    static boolean alreadyOpen(Path file, LongFunction<String> commandOf) {
        return DesktopEndpointClient.alreadyOpen(file, commandOf);
    }

    static boolean isDesktopShell(String command) {
        return DesktopEndpointClient.isDesktopShell(command);
    }

    private void report(LaunchResult result) {
        if (result.started()) {
            log.info("已打开桌面窗口 {}", result.message());
        } else {
            log.info("{}", result.message());
        }
    }

    /** 启动成功只表示进程已经创建，窗口是否真的打开要继续观察。 */
    private LaunchResult startProcess(ProcessBuilder builder, ProcessStarter starter, Path logFile, String url)
        throws IOException {
        Process process = starter.start(builder);
        launchedProcesses.add(process);
        process.onExit().thenRun(() -> launchedProcesses.remove(process));
        watchWindow(process, logFile, url);
        return LaunchResult.started("正在打开桌面窗口（Tauri）；Web 工作台同样可用：" + url + "。");
    }

    /** 启动参数逐个传给进程，工作台令牌单独放到子进程环境里。 */
    private ProcessBuilder buildDesktopProcess(List<String> command, Path workDir, String url, Path logFile) {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(workDir.toFile());
        Map<String, String> env = builder.environment();
        env.put("PILOT_URL", url);
        if (localControlGuard != null && localControlGuard.enabled()) {
            env.put(LocalControlGuard.ENV_NAME, localControlGuard.token());
        }
        env.put("PILOT_BROWSER_HOME", browserHome.directory().toString());
        env.put("PILOT_DESKTOP_ENDPOINT", browserHome.desktopEndpoint().toString());
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
        return builder;
    }

    /** 不阻塞服务启动：后台轮询确认窗口就绪，异常退出或超时时记录日志与 Web 工作台回退入口。 */
    private void watchWindow(Process process, Path logFile, String url) {
        Thread thread = new Thread(() -> pollWindowUntilReady(process, logFile, url), "pilot-desktop-window-check");
        thread.setDaemon(true);
        thread.start();
    }

    private void pollWindowUntilReady(Process process, Path logFile, String url) {
        try {
            awaitWindowReady(process, logFile, url);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 进程启动不代表窗口已就绪，要等它写出可用的控制地址。 */
    private void awaitWindowReady(Process process, Path logFile, String url) throws InterruptedException {
        long deadline = System.nanoTime() + WINDOW_TIMEOUT.toNanos();
        while (System.nanoTime() < deadline) {
            if (alreadyOpen(browserHome.desktopEndpoint())) return;
            if (!process.isAlive()) {
                log.warn("桌面窗口进程已退出（退出码 {}），请查看 {}；可访问 {} 使用 Web 工作台。", process.exitValue(), logFile, url);
                return;
            }
            Thread.sleep(200);
        }
        log.warn("桌面窗口在 {} 秒内没有就绪，请查看 {}；可访问 {} 使用 Web 工作台。", WINDOW_TIMEOUT.toSeconds(), logFile, url);
    }

    private String webUrl() {
        return "http://127.0.0.1:" + port();
    }

    private String port() {
        return environment.getProperty("local.server.port", environment.getProperty("server.port", "9999"));
    }
}
