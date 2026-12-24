package com.pilot.server.browser;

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
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import com.pilot.core.util.HostOs;
import com.pilot.kit.util.Checks;
import com.pilot.server.browser.BrowserRuntime.CdpDiscoveryCandidate;
import com.pilot.server.browser.BrowserRuntime.CdpProbeResult;
import com.pilot.server.browser.BrowserRuntime.LaunchCdpResult;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 本机外部 Chrome/Edge CDP 调试端口的探测、自动发现与一键拉起服务：
 * 直连回环地址并显式绕过代理、禁用重定向，防止系统代理干扰或 SSRF 风险。
 */
@Slf4j
class BrowserCdpDiscovery {

    static final int DEFAULT_CDP_PORT = 9222; // 默认远程调试端口
    static final int MIN_CDP_PORT = 1024; // 允许的最小非特权端口
    static final int MAX_CDP_PORT = 65535; // 允许的最大端口
    static final long CDP_LAUNCH_POLL_INTERVAL_MS = 250L; // 拉起后轮询间隔
    static final long CDP_LAUNCH_TIMEOUT_MS = 6_000L; // 拉起后等待就绪上限
    static final Duration CDP_PROBE_TIMEOUT = Duration.ofSeconds(2); // 单次版本探测超时
    static final Duration CDP_DISCOVER_TIMEOUT = Duration.ofMillis(400); // 扫描探测超时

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

    private final ObjectMapper mapper; // CDP JSON 解析器

    BrowserCdpDiscovery(ObjectMapper mapper) {
        this.mapper = Checks.isNotNull(mapper, "ObjectMapper 不能为空");
    }

    /** 探测指定本机回环 CDP 端点版本信息 */
    CdpProbeResult probe(String rawEndpoint) {
        return probe(rawEndpoint, CDP_PROBE_TIMEOUT);
    }

    /** 先核对调试地址，地址写错和浏览器没开是两种问题。 */
    CdpProbeResult probe(String rawEndpoint, Duration timeout) {
        String normalized;
        try {
            normalized = BrowserSettings.normalizeCdpEndpoint(rawEndpoint);
        } catch (IllegalArgumentException e) {
            return new CdpProbeResult(false, "", "", "", e.getMessage());
        }
        if (normalized.isEmpty()) {
            return new CdpProbeResult(false, "", "", "", "请先填写本机 Chrome CDP 端点地址（例如 http://127.0.0.1:9222）");
        }
        return sendVersionProbe(normalized, timeout);
    }

    /** 扫描本机 DevToolsActivePort 与常用端口，返回全部存活的 CDP 调试实例 */
    List<CdpDiscoveryCandidate> discover(Path browserHomeDir) {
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

    /** 候选端口可能早就失效了，只列出现在能问到版本的浏览器。 */
    List<CdpDiscoveryCandidate> discover(Map<String, String> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        List<CdpDiscoveryCandidate> found = new ArrayList<>();
        for (Map.Entry<String, String> entry : candidates.entrySet()) {
            CdpProbeResult probe = probe(entry.getKey(), CDP_DISCOVER_TIMEOUT);
            if (probe.ok()) {
                // 确认是调试服务后再数标签页，省得向其他服务要页面列表。
                int tabCount = countCdpPageTabs(probe.endpoint());
                found.add(new CdpDiscoveryCandidate(probe.endpoint(), probe.browser(), probe.protocolVersion(),
                    tabCount, entry.getValue()));
            }
        }
        return List.copyOf(found);
    }

    /** 跨平台一键拉起本机带远程调试端口的 Chrome/Edge 进程，并轮询等待端口就绪 */
    LaunchCdpResult launchLocalDebugChrome(int requestedPort, Path browserHomeDir, LaunchHooks hooks) {
        if (requestedPort < MIN_CDP_PORT || requestedPort > MAX_CDP_PORT) {
            return new LaunchCdpResult(false, "", "", "", false,
                "调试端口必须在 " + MIN_CDP_PORT + " 到 " + MAX_CDP_PORT + " 之间");
        }
        String endpoint = "http://127.0.0.1:" + requestedPort;
        if (!hooks.desktopAvailable().getAsBoolean()) {
            return new LaunchCdpResult(false, endpoint, "", "", false, "当前运行环境没有交互式桌面会话，无法直接拉起本机 Chrome 窗口。");
        }
        // 用户已经在这个端口开了调试窗口，就直接复用。
        CdpProbeResult existing = probe(endpoint, CDP_DISCOVER_TIMEOUT);
        if (existing.ok()) {
            return new LaunchCdpResult(true, endpoint, existing.browser(), existing.protocolVersion(), true, "");
        }
        Path executable = hooks.resolveExecutable().get();
        if (executable == null) {
            return new LaunchCdpResult(false, endpoint, "", "", false,
                "未在本机找到 Chrome、Edge、Brave 或 Chromium 可执行文件。请先安装浏览器，或使用下方命令手动启动调试端口。");
        }
        // 另建一个用户目录，和日常浏览器的登录状态分开。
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
            return new LaunchCdpResult(false, endpoint, "", "", false,
                "启动本机调试浏览器失败：" + detail + "。请检查权限或使用下方命令手动启动。");
        }
        // 进程启动了不等于调试端口已经能连。
        return awaitLaunchedEndpoint(endpoint, executable, hooks);
    }

    static List<Path> devToolsActivePortFiles(String osName, Path userHome, Map<String, String> environment,
        Path browserHomeDir) {
        return BrowserCdpPlatformLocator.devToolsActivePortFiles(osName, userHome, environment, browserHomeDir);
    }

    static int parseDevToolsActivePort(Path file) {
        return BrowserCdpPlatformLocator.parseDevToolsActivePort(file);
    }

    static List<Path> localBrowserExecutableCandidates(String osName, Map<String, String> environment) {
        return BrowserCdpPlatformLocator.localBrowserExecutableCandidates(osName, environment);
    }

    static Path resolveLocalBrowserExecutable() {
        return BrowserCdpPlatformLocator.resolveLocalBrowserExecutable();
    }

    static void startDetachedProcess(List<String> command) throws IOException {
        BrowserCdpPlatformLocator.startDetachedProcess(command);
    }

    /** 先问浏览器版本，把连不上、超时和响应格式不对分开提示。 */
    private CdpProbeResult sendVersionProbe(String normalized, Duration timeout) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(normalized + "/json/version")).timeout(timeout)
            .header("Accept", "application/json").GET().build();
        try {
            HttpResponse<String> response =
                CDP_PROBE_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return parseVersionResponse(normalized, response);
        } catch (HttpTimeoutException e) {
            return new CdpProbeResult(false, normalized, "", "",
                "连接 " + normalized + " 超时，请确认本机 Chrome/Edge 已使用 --remote-debugging-port=9222 启动且端口畅通");
        } catch (InterruptedException e) {
            // 把中断标记还给调用方，方便外层也停止等待。
            Thread.currentThread().interrupt();
            return new CdpProbeResult(false, normalized, "", "", "探测本机 CDP 端点被中断");
        } catch (IOException e) {
            return probeIoFailure(normalized, e);
        } catch (RuntimeException e) {
            return new CdpProbeResult(false, normalized, "", "", "端点响应解析失败，请确认该端口为 Chrome/Edge CDP 调试服务");
        }
    }

    /** 端口能返回 JSON 还不够，要能认出调试服务的版本信息。 */
    private CdpProbeResult parseVersionResponse(String normalized, HttpResponse<String> response) {
        if (response.statusCode() != 200) {
            return new CdpProbeResult(false, normalized, "", "",
                "端点返回 HTTP " + response.statusCode() + "，请确认填写的是 Chrome/Edge 远程调试端口（如 --remote-debugging-port=9222）");
        }
        JsonNode root = mapper.readTree(response.body());
        if (root == null || !root.isObject()) {
            return new CdpProbeResult(false, normalized, "", "", "端点响应不是有效的 CDP JSON，请确认该端口为 Chrome/Edge 调试服务");
        }
        // 有些浏览器只给其中一个版本字段。
        String browser = root.path("Browser").asString("").strip();
        String protocolVersion = root.path("Protocol-Version").asString("").strip();
        if (browser.isEmpty() && protocolVersion.isEmpty()) {
            return new CdpProbeResult(false, normalized, "", "",
                "端点响应缺少 Browser / Protocol-Version 字段，该端口可能不是 Chrome/Edge CDP 调试服务");
        }
        return new CdpProbeResult(true, normalized, browser, protocolVersion, "");
    }

    /** 连接被拒绝时给出启动提示，其他错误保留具体原因。 */
    private static CdpProbeResult probeIoFailure(String normalized, IOException e) {
        if (hasCause(e, ConnectException.class)) {
            return new CdpProbeResult(false, normalized, "", "",
                "无法连接到 " + normalized + "（连接被拒绝）。请先用 --remote-debugging-port=9222 启动本机 Chrome 或 Edge 后重试");
        }
        String detail =
            e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
        return new CdpProbeResult(false, normalized, "", "",
            "探测 " + normalized + " 失败：" + detail + "。请确认已用 --remote-debugging-port=9222 启动 Chrome/Edge");
    }

    /** 标签页数仅供选择浏览器时参考，读不到也保留这个候选项。 */
    private int countCdpPageTabs(String endpoint) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint + "/json/list")).timeout(CDP_DISCOVER_TIMEOUT)
            .header("Accept", "application/json").GET().build();
        try {
            HttpResponse<String> response =
                CDP_PROBE_CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) return 0;
            // 调试列表还会列出后台进程，只把网页算作标签页。
            return countPageItems(mapper.readTree(response.body()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (IOException | RuntimeException e) {
            log.debug("统计 {} 标签页数量失败：{}", endpoint, e.getMessage());
            return 0;
        }
    }

    private static int countPageItems(JsonNode list) {
        if (list == null || !list.isArray()) return 0;
        int count = 0;
        for (JsonNode item : list) {
            if ("page".equals(item.path("type").asString(""))) count++;
        }
        return count;
    }

    /** 浏览器刚启动时端口可能还没开，给它一点时间再判断。 */
    private LaunchCdpResult awaitLaunchedEndpoint(String endpoint, Path executable, LaunchHooks hooks) {
        long pollIntervalMs = Math.max(10L, hooks.pollIntervalMs().getAsLong());
        long deadline = System.currentTimeMillis() + Math.max(pollIntervalMs, hooks.timeoutMs().getAsLong());
        while (true) {
            CdpProbeResult probe = probe(endpoint, CDP_DISCOVER_TIMEOUT);
            if (probe.ok()) {
                return new LaunchCdpResult(true, endpoint, probe.browser(), probe.protocolVersion(), false, "");
            }
            // 最后一次等待只用剩下的时间，别再多等一整轮。
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                break;
            }
            try {
                Thread.sleep(Math.min(pollIntervalMs, remaining));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new LaunchCdpResult(false, endpoint, "", "", false, "等待本机 Chrome 调试端口启动被中断");
            }
        }
        return new LaunchCdpResult(false, endpoint, "", "", false,
            "已启动本机浏览器（" + executable.getFileName() + "），但未能连接到 " + endpoint + "。请确认端口未被占用或尝试使用下方命令手动启动。");
    }

    /** 连接失败可能包在其他异常里，沿着原因往里找，才能给出对应提示。 */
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
}
