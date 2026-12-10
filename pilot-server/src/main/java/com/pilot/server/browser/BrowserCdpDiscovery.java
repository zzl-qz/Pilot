package com.pilot.server.browser;

import java.io.BufferedReader;
import java.io.IOException;
import java.net.ConnectException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.pilot.core.util.HostOs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 本机外部 Chrome/Edge CDP 调试端口的探测、跨平台发现与一键拉起工具。
 *
 * <p>直连回环地址并显式绕过代理、禁用重定向，防止系统代理干扰或 SSRF 风险。
 */
@Slf4j
final class BrowserCdpDiscovery {
    static final int DEFAULT_CDP_PORT = 9222;
    static final int MIN_CDP_PORT = 1024;
    static final int MAX_CDP_PORT = 65535;
    static final long CDP_LAUNCH_POLL_INTERVAL_MS = 250L;
    static final long CDP_LAUNCH_TIMEOUT_MS = 6_000L;
    static final Duration CDP_PROBE_TIMEOUT = Duration.ofSeconds(2);
    static final Duration CDP_DISCOVER_TIMEOUT = Duration.ofMillis(400);
    private static final List<String> DEFAULT_CDP_SCAN_ENDPOINTS = List.of("http://127.0.0.1:9222",
        "http://127.0.0.1:9223", "http://127.0.0.1:9224", "http://127.0.0.1:9229", "http://127.0.0.1:9333");
    private static final HttpClient CDP_PROBE_CLIENT =
        HttpClient.newBuilder().proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER)
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(CDP_PROBE_TIMEOUT).build();

    @FunctionalInterface
    interface ProcessStarter {
        void start(List<String> command) throws IOException;
    }

    record LaunchHooks(BooleanSupplier desktopAvailable, Supplier<Path> resolveExecutable,
        ProcessStarter processStarter, LongSupplier pollIntervalMs, LongSupplier timeoutMs) {
    }

    private final ObjectMapper mapper;

    BrowserCdpDiscovery(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    BrowserRuntime.CdpProbeResult probe(String rawEndpoint) {
        return probe(rawEndpoint, CDP_PROBE_TIMEOUT);
    }

    BrowserRuntime.CdpProbeResult probe(String rawEndpoint, Duration timeout) {
        String normalized;
        try {
            normalized = BrowserSettings.normalizeCdpEndpoint(rawEndpoint);
        } catch (IllegalArgumentException e) {
            return new BrowserRuntime.CdpProbeResult(false, "", "", "", e.getMessage());
        }
        if (normalized.isEmpty()) {
            return new BrowserRuntime.CdpProbeResult(false, "", "", "",
                "请先填写本机 Chrome CDP 端点地址（例如 http://127.0.0.1:9222）");
        }
        return sendVersionProbe(normalized, timeout);
    }

    private BrowserRuntime.CdpProbeResult sendVersionProbe(String normalized, Duration timeout) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(normalized + "/json/version")).timeout(timeout)
            .header("Accept", "application/json").GET().build();
        try {
            HttpResponse<String> response =
                CDP_PROBE_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return parseVersionResponse(normalized, response);
        } catch (HttpTimeoutException e) {
            return new BrowserRuntime.CdpProbeResult(false, normalized, "", "",
                "连接 " + normalized + " 超时，请确认本机 Chrome/Edge 已使用 --remote-debugging-port=9222 启动且端口畅通");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new BrowserRuntime.CdpProbeResult(false, normalized, "", "", "探测本机 CDP 端点被中断");
        } catch (IOException e) {
            return probeIoFailure(normalized, e);
        } catch (RuntimeException e) {
            return new BrowserRuntime.CdpProbeResult(false, normalized, "", "",
                "端点响应解析失败，请确认该端口为 Chrome/Edge CDP 调试服务");
        }
    }

    private BrowserRuntime.CdpProbeResult parseVersionResponse(String normalized, HttpResponse<String> response) {
        if (response.statusCode() != 200) {
            return new BrowserRuntime.CdpProbeResult(false, normalized, "", "",
                "端点返回 HTTP " + response.statusCode() + "，请确认填写的是 Chrome/Edge 远程调试端口（如 --remote-debugging-port=9222）");
        }
        JsonNode root = mapper.readTree(response.body());
        if (root == null || !root.isObject()) {
            return new BrowserRuntime.CdpProbeResult(false, normalized, "", "",
                "端点响应不是有效的 CDP JSON，请确认该端口为 Chrome/Edge 调试服务");
        }
        String browser = root.path("Browser").asString("").strip();
        String protocolVersion = root.path("Protocol-Version").asString("").strip();
        if (browser.isEmpty() && protocolVersion.isEmpty()) {
            return new BrowserRuntime.CdpProbeResult(false, normalized, "", "",
                "端点响应缺少 Browser / Protocol-Version 字段，该端口可能不是 Chrome/Edge CDP 调试服务");
        }
        return new BrowserRuntime.CdpProbeResult(true, normalized, browser, protocolVersion, "");
    }

    private static BrowserRuntime.CdpProbeResult probeIoFailure(String normalized, IOException e) {
        if (hasCause(e, ConnectException.class)) {
            return new BrowserRuntime.CdpProbeResult(false, normalized, "", "",
                "无法连接到 " + normalized + "（连接被拒绝）。请先用 --remote-debugging-port=9222 启动本机 Chrome 或 Edge 后重试");
        }
        String detail =
            e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
        return new BrowserRuntime.CdpProbeResult(false, normalized, "", "",
            "探测 " + normalized + " 失败：" + detail + "。请确认已用 --remote-debugging-port=9222 启动 Chrome/Edge");
    }

    List<BrowserRuntime.CdpDiscoveryCandidate> discover(Path browserHomeDir) {
        Map<String, String> candidates = new LinkedHashMap<>();
        Path userHome = Path.of(System.getProperty("user.home", "."));
        for (Path activePortFile : devToolsActivePortFiles(HostOs.name(), userHome, System.getenv(), browserHomeDir)) {
            int port = parseDevToolsActivePort(activePortFile);
            if (port >= MIN_CDP_PORT && port <= MAX_CDP_PORT) {
                candidates.putIfAbsent("http://127.0.0.1:" + port, "devtools-active-port");
            }
        }
        for (String endpoint : DEFAULT_CDP_SCAN_ENDPOINTS) {
            candidates.putIfAbsent(endpoint, "port-scan");
        }
        return discover(candidates);
    }

    List<BrowserRuntime.CdpDiscoveryCandidate> discover(Map<String, String> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<BrowserRuntime.CdpDiscoveryCandidate> found = new ArrayList<>();
        for (Map.Entry<String, String> entry : candidates.entrySet()) {
            BrowserRuntime.CdpProbeResult probe = probe(entry.getKey(), CDP_DISCOVER_TIMEOUT);
            if (probe.ok()) {
                int tabCount = countCdpPageTabs(probe.endpoint());
                found.add(new BrowserRuntime.CdpDiscoveryCandidate(probe.endpoint(), probe.browser(),
                    probe.protocolVersion(), tabCount, entry.getValue()));
            }
        }
        return List.copyOf(found);
    }

    private int countCdpPageTabs(String endpoint) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint + "/json/list")).timeout(CDP_DISCOVER_TIMEOUT)
            .header("Accept", "application/json").GET().build();
        try {
            HttpResponse<String> response =
                CDP_PROBE_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                return 0;
            }
            JsonNode list = mapper.readTree(response.body());
            if (list == null || !list.isArray()) {
                return 0;
            }
            int count = 0;
            for (JsonNode item : list) {
                if ("page".equals(item.path("type").asString(""))) {
                    count++;
                }
            }
            return count;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (IOException | RuntimeException e) {
            log.debug("统计 {} 标签页数量失败：{}", endpoint, e.getMessage());
            return 0;
        }
    }

    BrowserRuntime.LaunchCdpResult launchLocalDebugChrome(int requestedPort, Path browserHomeDir, LaunchHooks hooks) {
        if (requestedPort < MIN_CDP_PORT || requestedPort > MAX_CDP_PORT) {
            return new BrowserRuntime.LaunchCdpResult(false, "", "", "", false,
                "调试端口必须在 " + MIN_CDP_PORT + " 到 " + MAX_CDP_PORT + " 之间");
        }
        String endpoint = "http://127.0.0.1:" + requestedPort;
        if (!hooks.desktopAvailable().getAsBoolean()) {
            return new BrowserRuntime.LaunchCdpResult(false, endpoint, "", "", false,
                "当前运行环境没有交互式桌面会话，无法直接拉起本机 Chrome 窗口。");
        }
        BrowserRuntime.CdpProbeResult existing = probe(endpoint, CDP_DISCOVER_TIMEOUT);
        if (existing.ok()) {
            return new BrowserRuntime.LaunchCdpResult(true, endpoint, existing.browser(), existing.protocolVersion(),
                true, "");
        }
        Path executable = hooks.resolveExecutable().get();
        if (executable == null) {
            return new BrowserRuntime.LaunchCdpResult(false, endpoint, "", "", false,
                "未在本机找到 Chrome、Edge、Brave 或 Chromium 可执行文件。请先安装浏览器，或使用下方命令手动启动调试端口。");
        }
        Path profileDir = browserHomeDir.resolve("chrome-debug-profile").toAbsolutePath().normalize();
        try {
            Files.createDirectories(profileDir);
            List<String> command = List.of(executable.toString(), "--remote-debugging-port=" + requestedPort,
                "--user-data-dir=" + profileDir, "--no-first-run", "--no-default-browser-check");
            hooks.processStarter().start(command);
            log.info("已启动本机调试浏览器: executable={}, port={}, profileDir={}", executable, requestedPort, profileDir);
        } catch (IOException e) {
            String detail =
                e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
            return new BrowserRuntime.LaunchCdpResult(false, endpoint, "", "", false,
                "启动本机调试浏览器失败：" + detail + "。请检查权限或使用下方命令手动启动。");
        }
        return awaitLaunchedEndpoint(endpoint, executable, hooks);
    }

    private BrowserRuntime.LaunchCdpResult awaitLaunchedEndpoint(String endpoint, Path executable, LaunchHooks hooks) {
        long pollIntervalMs = Math.max(10L, hooks.pollIntervalMs().getAsLong());
        long deadline = System.currentTimeMillis() + Math.max(pollIntervalMs, hooks.timeoutMs().getAsLong());
        while (true) {
            BrowserRuntime.CdpProbeResult probe = probe(endpoint, CDP_DISCOVER_TIMEOUT);
            if (probe.ok()) {
                return new BrowserRuntime.LaunchCdpResult(true, endpoint, probe.browser(), probe.protocolVersion(),
                    false, "");
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            try {
                Thread.sleep(Math.min(pollIntervalMs, remaining));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new BrowserRuntime.LaunchCdpResult(false, endpoint, "", "", false, "等待本机 Chrome 调试端口启动被中断");
            }
        }
        return new BrowserRuntime.LaunchCdpResult(false, endpoint, "", "", false,
            "已启动本机浏览器（" + executable.getFileName() + "），但未能连接到 " + endpoint + "。请确认端口未被占用或尝试使用下方命令手动启动。");
    }

    static List<Path> devToolsActivePortFiles(String osName, Path userHome, Map<String, String> environment,
        Path browserHomeDir) {
        Set<Path> files = new LinkedHashSet<>();
        if (browserHomeDir != null) {
            files.add(browserHomeDir.resolve("chrome-debug-profile").resolve("DevToolsActivePort"));
        }
        Path home = userHome == null ? Path.of(".") : userHome;
        if (HostOs.isMac(osName)) {
            Path appSupport = home.resolve("Library").resolve("Application Support");
            files.add(appSupport.resolve("Google").resolve("Chrome").resolve("DevToolsActivePort"));
            files.add(appSupport.resolve("Google").resolve("Chrome Canary").resolve("DevToolsActivePort"));
            files.add(appSupport.resolve("Microsoft Edge").resolve("DevToolsActivePort"));
            files.add(appSupport.resolve("BraveSoftware").resolve("Brave-Browser").resolve("DevToolsActivePort"));
            files.add(appSupport.resolve("Chromium").resolve("DevToolsActivePort"));
        } else if (HostOs.isWindows(osName)) {
            String localAppData = envIgnoreCase(environment, "LOCALAPPDATA");
            Path base = nonBlank(localAppData) ? Path.of(localAppData) : home.resolve("AppData").resolve("Local");
            files.add(base.resolve("Google").resolve("Chrome").resolve("User Data").resolve("DevToolsActivePort"));
            files.add(base.resolve("Microsoft").resolve("Edge").resolve("User Data").resolve("DevToolsActivePort"));
            files.add(base.resolve("BraveSoftware").resolve("Brave-Browser").resolve("User Data")
                .resolve("DevToolsActivePort"));
            files.add(base.resolve("Chromium").resolve("User Data").resolve("DevToolsActivePort"));
        } else {
            String xdgConfig = envIgnoreCase(environment, "XDG_CONFIG_HOME");
            Path configBase = nonBlank(xdgConfig) ? Path.of(xdgConfig) : home.resolve(".config");
            files.add(configBase.resolve("google-chrome").resolve("DevToolsActivePort"));
            files.add(configBase.resolve("microsoft-edge").resolve("DevToolsActivePort"));
            files.add(configBase.resolve("BraveSoftware").resolve("Brave-Browser").resolve("DevToolsActivePort"));
            files.add(configBase.resolve("chromium").resolve("DevToolsActivePort"));
            files.add(home.resolve("snap").resolve("chromium").resolve("common").resolve("chromium")
                .resolve("DevToolsActivePort"));
        }
        return List.copyOf(files);
    }

    static int parseDevToolsActivePort(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return -1;
        }
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String firstLine = reader.readLine();
            if (firstLine == null || firstLine.isBlank()) {
                return -1;
            }
            int port = Integer.parseInt(firstLine.strip());
            return port >= MIN_CDP_PORT && port <= MAX_CDP_PORT ? port : -1;
        } catch (IOException | NumberFormatException e) {
            log.debug("忽略无效的 DevToolsActivePort 文件（{}）：{}", file, e.getMessage());
            return -1;
        }
    }

    static List<Path> localBrowserExecutableCandidates(String osName, Map<String, String> environment) {
        Set<Path> candidates = new LinkedHashSet<>();
        if (HostOs.isMac(osName)) {
            candidates.add(Path.of("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"));
            candidates.add(Path.of("/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"));
            candidates.add(Path.of("/Applications/Brave Browser.app/Contents/MacOS/Brave Browser"));
            candidates.add(Path.of("/Applications/Chromium.app/Contents/MacOS/Chromium"));
        } else if (HostOs.isWindows(osName)) {
            addWindowsBrowserCandidates(candidates, environment);
        } else {
            addLinuxBrowserCandidates(candidates, environment);
        }
        return List.copyOf(candidates);
    }

    private static void addWindowsBrowserCandidates(Set<Path> candidates, Map<String, String> environment) {
        List<String> roots = new ArrayList<>();
        for (String key : List.of("ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA")) {
            String value = envIgnoreCase(environment, key);
            if (nonBlank(value)) {
                roots.add(value.strip());
            }
        }
        String[][] relativePaths =
            {{"Google", "Chrome", "Application", "chrome.exe"}, {"Microsoft", "Edge", "Application", "msedge.exe"},
                {"BraveSoftware", "Brave-Browser", "Application", "brave.exe"}};
        for (String[] rel : relativePaths) {
            for (String root : roots) {
                candidates.add(Path.of(root, rel));
            }
        }
    }

    private static void addLinuxBrowserCandidates(Set<Path> candidates, Map<String, String> environment) {
        Set<Path> dirs = new LinkedHashSet<>();
        String pathEnv = envIgnoreCase(environment, "PATH");
        if (nonBlank(pathEnv)) {
            for (String part : pathEnv.split(":")) {
                if (nonBlank(part)) {
                    dirs.add(Path.of(part.strip()));
                }
            }
        }
        dirs.add(Path.of("/usr/bin"));
        dirs.add(Path.of("/usr/local/bin"));
        dirs.add(Path.of("/snap/bin"));
        List<String> names =
            List.of("google-chrome", "google-chrome-stable", "chromium", "chromium-browser", "microsoft-edge");
        for (String name : names) {
            for (Path dir : dirs) {
                candidates.add(dir.resolve(name));
            }
        }
    }

    static Path resolveLocalBrowserExecutable() {
        for (Path candidate : localBrowserExecutableCandidates(HostOs.name(), System.getenv())) {
            if (Files.isRegularFile(candidate) && (HostOs.isWindows() || Files.isExecutable(candidate))) {
                return candidate;
            }
        }
        return null;
    }

    static void startDetachedProcess(List<String> command) throws IOException {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        builder.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process = builder.start();
        try {
            process.getOutputStream().close();
        } catch (IOException e) {
            log.debug("关闭本机调试浏览器标准输入失败：{}", e.getMessage());
        }
    }

    private static boolean hasCause(Throwable error, Class<? extends Throwable> type) {
        Throwable current = error;
        while (current != null) {
            if (type.isInstance(current)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static String envIgnoreCase(Map<String, String> env, String key) {
        if (env == null || env.isEmpty()) {
            return null;
        }
        String direct = env.get(key);
        if (direct != null) {
            return direct;
        }
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (key.equalsIgnoreCase(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }
}
