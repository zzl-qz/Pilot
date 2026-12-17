package com.pilot.server.desktop;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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
import com.pilot.server.browser.BrowserHome;
import com.pilot.server.browser.BrowserRuntime;
import com.pilot.server.runtime.SourceLayout;
import com.pilot.server.security.LocalControlGuard;

import lombok.extern.slf4j.Slf4j;

/**
 * 服务起来后打开轻量原生桌面窗口（Tauri v2），浏览器访问同一个端口仍然是同一个 Web 工作台。
 *
 * <p>官方启动脚本、打包后的 jar、IDE / spring-boot:run 走同一条开窗链路；
 * 当没有图形桌面会话或未构建 Tauri 原生可执行文件时，给出明确指引并降级到 Web 工作台。
 */
@Component
@Slf4j
public class DesktopWindowLauncher {
    private static final Pattern PID = Pattern.compile("\"pid\"\\s*:\\s*(\\d+)");
    private static final Pattern CONTROL_PORT = Pattern.compile("\"controlPort\"\\s*:\\s*(\\d+)");
    private static final Pattern TOKEN = Pattern.compile("\"token\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern START_MILLIS = Pattern.compile("\"startMillis\"\\s*:\\s*(\\d+)");
    private static final Pattern WORKBENCH_ORIGIN = Pattern.compile("\"workbenchOrigin\"\\s*:\\s*\"([^\"]*)\"");
    /** 墙钟在两个进程里可能略有偏差，但足够区分系统复用 PID 后的另一个进程。 */
    private static final long START_TOLERANCE_MILLIS = 10_000L;
    private static final Duration WINDOW_TIMEOUT = Duration.ofSeconds(20);
    static final String BUILD_HINT = "node pilot-desktop-tauri/scripts/build-tauri-desktop.mjs --release";

    @FunctionalInterface
    interface ProcessStarter {
        Process start(ProcessBuilder builder) throws IOException;
    }

    private final Environment environment;
    private final BrowserHome browserHome;
    private final LocalControlGuard localControlGuard;
    private final Set<Process> launchedProcesses = ConcurrentHashMap.newKeySet();

    @Autowired
    public DesktopWindowLauncher(Environment environment, BrowserHome browserHome,
        LocalControlGuard localControlGuard) {
        this.environment = environment;
        this.browserHome = browserHome;
        this.localControlGuard = localControlGuard;
    }

    DesktopWindowLauncher(Environment environment, BrowserHome browserHome) {
        this(environment, browserHome, null);
    }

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

    private void report(LaunchResult result) {
        if (result.started()) {
            log.info("已打开桌面窗口 {}", result.message());
        } else {
            log.info("{}", result.message());
        }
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
                return LaunchResult.unavailable("没有找到 Pilot 桌面目录，桌面窗口不可用；可访问 " + webUrl() + " 使用 Web 工作台。");
            }
            if (!desktopAvailable.getAsBoolean()) {
                return LaunchResult.unavailable("当前没有可用的图形桌面，桌面窗口无法打开；请访问 " + webUrl() + " 使用 Web 工作台。");
            }
            if (alreadyOpen(browserHome.desktopEndpoint())) {
                return alreadyOpenResult(browserHome.desktopEndpoint());
            }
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

    private LaunchResult startProcess(ProcessBuilder builder, ProcessStarter starter, Path logFile, String url)
        throws IOException {
        Process process = starter.start(builder);
        launchedProcesses.add(process);
        process.onExit().thenRun(() -> launchedProcesses.remove(process));
        watchWindow(process, logFile, url);
        return LaunchResult.started("正在打开桌面窗口（Tauri）；Web 工作台同样可用：" + url + "。");
    }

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

    private String port() {
        return environment.getProperty("local.server.port", environment.getProperty("server.port", "9999"));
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
     * 发行包布局：{@code app/pilot-server.jar} 与 {@code app/pilot-desktop-tauri/} 同级。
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
        return Files.isDirectory(appDir.resolve("pilot-desktop-tauri"))
            && Files.isRegularFile(appDir.resolve("pilot-server.jar")) ? appDir : null;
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

    /** 统一按路径分隔符归一，Windows / macOS / Linux 的 Tauri 桌面壳可执行文件都能识别。 */
    static boolean isDesktopShell(String command) {
        String name = command.toLowerCase(Locale.ROOT).replace('\\', '/');
        return name.contains("pilot-desktop-tauri") || name.contains("pilot.app") || name.endsWith("/pilot")
            || name.contains("pilot.exe");
    }

    /** 服务端重启且桌面壳仍在运行时，通过受令牌保护的本地控制口推送新控制面 Cookie，避免旧 Cookie 导致 403。 */
    boolean syncRunningWindowAuth(Path endpointFile) {
        return syncRunningWindow(endpointFile) == SyncOutcome.SYNCED;
    }

    LaunchResult alreadyOpenResult(Path endpointFile) {
        SyncOutcome outcome = syncRunningWindow(endpointFile);
        if (outcome == SyncOutcome.SYNCED) {
            return LaunchResult.already("桌面窗口已经在运行，已同步最新工作台令牌并切换到该窗口。");
        }
        if (outcome == SyncOutcome.ORIGIN_MISMATCH) {
            return LaunchResult.already("检测到另一个端口的桌面窗口正在运行，未覆盖其会话令牌；请访问 " + webUrl() + " 使用当前工作台，或关闭旧桌面窗口后重试。");
        }
        return LaunchResult.already("桌面窗口已在运行，但未能自动同步最新工作台令牌；若写操作提示 403，请重启桌面窗口或直接访问 " + webUrl() + "。");
    }

    SyncOutcome syncRunningWindow(Path endpointFile) {
        Optional<RunningEndpoint> endpoint = readRunningEndpoint(endpointFile);
        if (endpoint.isEmpty()) {
            return SyncOutcome.FAILED;
        }
        RunningEndpoint target = endpoint.get();
        String expectedOrigin = normalizeOrigin(webUrl());
        if (target.workbenchOrigin() != null && !target.workbenchOrigin().isBlank()
            && !normalizeOrigin(target.workbenchOrigin()).equals(expectedOrigin)) {
            log.warn("运行中的 Tauri 桌面窗口绑定在 {}，与当前服务 {} 不一致，跳过令牌同步以免覆盖其会话", target.workbenchOrigin(), expectedOrigin);
            return SyncOutcome.ORIGIN_MISMATCH;
        }
        boolean hasGuard = localControlGuard != null && localControlGuard.enabled() && localControlGuard.token() != null
            && !localControlGuard.token().isBlank();
        String route = hasGuard ? "/sync-control-token" : "/focus";
        String body =
            hasGuard ? "{\"controlToken\":\"" + escapeJson(localControlGuard.token()) + "\",\"focus\":true}" : "{}";
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + target.controlPort() + route)).timeout(Duration.ofSeconds(2))
                .header("X-Pilot-Token", target.token()).header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                log.info("已向运行中的 Tauri 桌面窗口同步工作台控制令牌（端口={}）", target.controlPort());
                return SyncOutcome.SYNCED;
            }
            log.warn("向运行中的 Tauri 桌面窗口同步控制令牌失败（HTTP {}）", response.statusCode());
        } catch (Exception e) {
            log.warn("向运行中的 Tauri 桌面窗口同步控制令牌异常：{}", e.getMessage());
        }
        return SyncOutcome.FAILED;
    }

    static Optional<RunningEndpoint> readRunningEndpoint(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            String json = Files.readString(file);
            Matcher portMatcher = CONTROL_PORT.matcher(json);
            Matcher tokenMatcher = TOKEN.matcher(json);
            if (!portMatcher.find() || !tokenMatcher.find()) {
                return Optional.empty();
            }
            int port = Integer.parseInt(portMatcher.group(1));
            String token = tokenMatcher.group(1);
            if (port <= 0 || port > 65535 || token.isBlank()) {
                return Optional.empty();
            }
            Matcher originMatcher = WORKBENCH_ORIGIN.matcher(json);
            String origin = originMatcher.find() ? originMatcher.group(1) : "";
            return Optional.of(new RunningEndpoint(port, token, origin));
        } catch (IOException | NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static String normalizeOrigin(String value) {
        String trimmed = value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static String escapeJson(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    enum SyncOutcome {
        SYNCED, ORIGIN_MISMATCH, FAILED
    }

    record RunningEndpoint(int controlPort, String token, String workbenchOrigin) {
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
