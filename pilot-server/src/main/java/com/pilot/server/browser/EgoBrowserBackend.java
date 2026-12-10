package com.pilot.server.browser;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

import org.springframework.core.io.ClassPathResource;

import com.pilot.core.browser.BrowserBackend;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.tool.Availability;
import com.pilot.core.util.HostOs;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import lombok.extern.slf4j.Slf4j;

/**
 * 可选的 Ego Lite ({@code ego-browser}) 外部浏览器引擎桥接后端。
 *
 * <p>默认保持零依赖关闭；仅当用户显式将浏览器引擎切换至 {@code ego} 时激活。
 * 通过跨平台可执行文件探测定位本机 {@code ego-browser}，经标准输入向 {@code ego-browser nodejs}
 * 传递结构化 JSON 载荷（零 Shell 注入），并保留 Pilot 的安全护栏（拦截整档清理 Cookie/缓存、
 * 禁止伪造 {@code sessionId}、透传宿主机事实元数据）。
 */
@Slf4j
public class EgoBrowserBackend implements BrowserBackend {
    static final String RESULT_MARKER = "__PILOT_EGO_RESULT__:";
    private static final String TEMPLATE_RESOURCE = "browser/ego-bridge-template.mjs";
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(3);
    private static final long PROBE_CACHE_TTL_MS = 15_000L;
    private static final Set<String> PROFILE_CLEAR_CDP_METHODS =
        Set.of("Network.clearBrowserCookies", "Network.clearBrowserCache");
    private static final Set<String> FORBIDDEN_CDP_METHODS =
        Set.of("Browser.close", "Browser.crash", "Browser.crashGpuProcess");

    /** 外部命令执行抽象，便于离线单元测试注入假实现。 */
    @FunctionalInterface
    interface CommandRunner {
        CommandOutput run(List<String> command, String stdin, Duration timeout)
            throws IOException, InterruptedException;
    }

    /** 外部命令标准输出与退出码。 */
    record CommandOutput(int exitCode, String stdout, String stderr) {
    }

    /** 本机 Ego Lite 只读探测结果。 */
    public record EgoProbeResult(boolean ok, String executable, String version, String error) {
        public EgoProbeResult {
            executable = executable == null ? "" : executable;
            version = version == null ? "" : version;
            error = error == null ? "" : error;
        }
    }

    private record EgoSessionState(String spaceName, Object spaceId, String activePageLabel, String lastUrl) {
    }

    private final ObjectMapper mapper;
    private final CommandRunner runner;
    private final Path explicitExecutable;
    private final String bridgeTemplate;
    private final ConcurrentMap<String, EgoSessionState> sessions = new ConcurrentHashMap<>();
    private volatile EgoProbeResult cachedProbe;
    private volatile long cachedProbeAtMs;

    public EgoBrowserBackend(ObjectMapper mapper) {
        this(mapper, EgoBrowserBackend::runProcess, explicitFromEnvironment());
    }

    EgoBrowserBackend(ObjectMapper mapper, CommandRunner runner, Path explicitExecutable) {
        this.mapper = mapper;
        this.runner = runner;
        this.explicitExecutable = explicitExecutable;
        this.bridgeTemplate = loadTemplate();
    }

    /** 跨平台探测本机 {@code ego-browser} 版本与可用状态（只读，不修改设置也不打开窗口）。 */
    public EgoProbeResult probe() {
        Path bin = resolveExecutable();
        if (bin == null) {
            return cacheProbe(
                new EgoProbeResult(false, "", "", "未检测到本机 ego-browser 可执行程序，请安装 Ego Lite 或继续使用 Pilot 内置 Stealth 引擎"));
        }
        try {
            CommandOutput out = runner.run(List.of(bin.toString(), "--version"), "", PROBE_TIMEOUT);
            if (out.exitCode() != 0) {
                String msg = firstNonBlank(out.stderr(), out.stdout(), "exitCode=" + out.exitCode());
                return cacheProbe(new EgoProbeResult(false, bin.toString(), "", "ego-browser 探测失败：" + msg));
            }
            String version = extractVersionSummary(firstNonBlank(out.stdout(), out.stderr()));
            return cacheProbe(new EgoProbeResult(true, bin.toString(), version, ""));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return cacheProbe(new EgoProbeResult(false, bin.toString(), "", "探测 ego-browser 被中断"));
        } catch (IOException e) {
            return cacheProbe(new EgoProbeResult(false, bin.toString(), "", "无法启动 ego-browser：" + e.getMessage()));
        }
    }

    /** 读取缓存的 Ego 探测状态（15 秒 TTL），避免频繁拉起子进程。 */
    public EgoProbeResult cachedProbe() {
        EgoProbeResult existing = cachedProbe;
        if (existing != null && System.currentTimeMillis() - cachedProbeAtMs < PROBE_CACHE_TTL_MS) {
            return existing;
        }
        return probe();
    }

    @Override
    public Availability availability() {
        EgoProbeResult status = cachedProbe();
        if (status.ok()) {
            return Availability.ready();
        }
        return Availability.unavailable(status.error());
    }

    @Override
    public Reply execute(String sessionId, Map<String, Object> command, Duration timeout) {
        String sid = sessionId == null || sessionId.isBlank() ? "default" : sessionId.strip();
        Map<String, Object> safeCommand = command == null ? Map.of() : command;
        enforceSecurityGuardrails(safeCommand);
        Path bin = resolveExecutable();
        if (bin == null) {
            throw new BrowserException("未检测到本机 ego-browser 可执行程序，请在设置中切回 Pilot 内置引擎。");
        }
        EgoSessionState state =
            sessions.computeIfAbsent(sid, k -> new EgoSessionState("pilot-" + shortHash(k), null, "p1", ""));
        String script = buildRunnerScript(state, safeCommand);
        Duration effectiveTimeout = timeout == null || timeout.isNegative() ? Duration.ofSeconds(45) : timeout;
        try {
            CommandOutput out = runner.run(List.of(bin.toString(), "nodejs"), script, effectiveTimeout);
            JsonNode payload = parseResultPayload(out);
            if (!payload.path("ok").asBoolean(false)) {
                String err = payload.path("error").asString("Ego Lite 执行失败");
                throw new BrowserException(err);
            }
            return toReply(sid, state, payload);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BrowserException("等待 Ego Lite 响应被中断");
        } catch (IOException e) {
            throw new BrowserException("调用 Ego Lite 失败：" + e.getMessage());
        }
    }

    @Override
    public void closeSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        EgoSessionState removed = sessions.remove(sessionId.strip());
        if (removed == null || removed.spaceId() == null) {
            return;
        }
        Path bin = resolveExecutable();
        if (bin == null) {
            return;
        }
        try {
            String script = buildRunnerScript(removed, Map.of("op", "close"));
            runner.run(List.of(bin.toString(), "nodejs"), script, Duration.ofSeconds(5));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            log.debug("关闭 Ego Lite 任务空间失败：{}", e.getMessage());
        }
    }

    @Override
    public String currentUrl(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        EgoSessionState state = sessions.get(sessionId.strip());
        return state == null || state.lastUrl().isEmpty() ? null : state.lastUrl();
    }

    /** 跨平台按优先级查找本机 {@code ego-browser} 可执行路径。 */
    static Path locateExecutable(String osName, Path userHome, Map<String, String> env, Path explicit) {
        if (explicit != null && isRunnableFile(explicit)) {
            return explicit.toAbsolutePath().normalize();
        }
        List<String> names = HostOs.isWindows(osName) ? List.of("ego-browser.exe", "ego-browser.cmd", "ego-browser")
            : List.of("ego-browser");
        String pathVar = envIgnoreCase(env, "PATH");
        if (!pathVar.isBlank()) {
            String sep = HostOs.isWindows(osName) ? ";" : ":";
            for (String dir : pathVar.split(sep)) {
                if (dir.isBlank()) {
                    continue;
                }
                for (String name : names) {
                    Path candidate = Path.of(dir.strip(), name);
                    if (isRunnableFile(candidate)) {
                        return candidate.toAbsolutePath().normalize();
                    }
                }
            }
        }
        Path home = userHome == null ? Path.of(".") : userHome;
        for (Path candidate : standardInstallCandidates(osName, home, env)) {
            if (isRunnableFile(candidate)) {
                return candidate.toAbsolutePath().normalize();
            }
        }
        return null;
    }

    static List<Path> standardInstallCandidates(String osName, Path home, Map<String, String> env) {
        List<Path> list = new ArrayList<>();
        if (HostOs.isWindows(osName)) {
            String localAppData = envIgnoreCase(env, "LOCALAPPDATA");
            Path base = localAppData.isBlank() ? home.resolve("AppData").resolve("Local") : Path.of(localAppData);
            list.add(base.resolve("ego").resolve("bin").resolve("ego-browser.exe"));
            list.add(base.resolve("Programs").resolve("ego").resolve("ego-browser.exe"));
            list.add(home.resolve(".local").resolve("bin").resolve("ego-browser.exe"));
            return list;
        }
        list.add(home.resolve(".local").resolve("bin").resolve("ego-browser"));
        list.add(Path.of("/opt/homebrew/bin/ego-browser"));
        list.add(Path.of("/usr/local/bin/ego-browser"));
        return list;
    }

    static void enforceSecurityGuardrails(Map<String, Object> command) {
        String op = String.valueOf(command.getOrDefault("op", "")).strip().toLowerCase(Locale.ROOT);
        if (!"cdp".equals(op)) {
            return;
        }
        String method = String.valueOf(command.getOrDefault("method", "")).strip();
        boolean allowClear = Boolean.TRUE.equals(command.get("allowProfileClear"));
        if (FORBIDDEN_CDP_METHODS.contains(method)) {
            throw new BrowserException("安全守卫已禁止通过 CDP 调用：" + method);
        }
        if (PROFILE_CLEAR_CDP_METHODS.contains(method) && !allowClear) {
            throw new BrowserException("已拦截整档破坏性命令 " + method + "：会清空所有站点的登录态或缓存。");
        }
        Object rawParams = command.get("params");
        if (rawParams instanceof Map<?, ?> params) {
            if (params.containsKey("sessionId")) {
                throw new BrowserException("不允许在 CDP params 中注入 sessionId。");
            }
            if ("Storage.clearCookies".equals(method) && !allowClear && !params.containsKey("browserContextId")) {
                throw new BrowserException("已拦截未限定上下文的 Storage.clearCookies。");
            }
        } else if ("Storage.clearCookies".equals(method) && !allowClear) {
            throw new BrowserException("已拦截未限定上下文的 Storage.clearCookies。");
        }
    }

    private Reply toReply(String sid, EgoSessionState previous, JsonNode payload) {
        String text = payload.path("text").asString("");
        String screenshot = payload.path("screenshot").isNull() ? null : payload.path("screenshot").asString(null);
        String url = payload.path("url").asString("");
        String title = payload.path("title").asString("");
        String activeLabel = payload.path("activePageLabel").asString(previous.activePageLabel());
        JsonNode spaceNode = payload.path("spaceId");
        Object spaceId = spaceNode.isNumber() ? spaceNode.asLong()
            : spaceNode.isString() ? spaceNode.asString() : previous.spaceId();
        sessions.put(sid, new EgoSessionState(previous.spaceName(), spaceId, activeLabel, url));
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("engine", "ego");
        if (!url.isEmpty()) {
            meta.put("url", url);
        }
        if (!title.isEmpty()) {
            meta.put("title", title);
        }
        if (spaceId != null) {
            meta.put("spaceId", spaceId);
        }
        return new Reply(text, screenshot, meta);
    }

    private String buildRunnerScript(EgoSessionState state, Map<String, Object> command) {
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("spaceName", state.spaceName());
        req.put("spaceId", state.spaceId());
        req.put("pageLabel", state.activePageLabel());
        req.put("command", command);
        try {
            return "const __PILOT_REQ__ = " + mapper.writeValueAsString(req) + ";\n" + bridgeTemplate;
        } catch (RuntimeException e) {
            throw new BrowserException("序列化 Ego Lite 请求失败：" + e.getMessage());
        }
    }

    private JsonNode parseResultPayload(CommandOutput out) {
        String stdout = out.stdout() == null ? "" : out.stdout();
        String stderr = out.stderr() == null ? "" : out.stderr();
        JsonNode found = scanMarker(stdout);
        if (found != null) {
            return found;
        }
        found = scanMarker(stderr);
        if (found != null) {
            return found;
        }
        String detail = firstNonBlank(stderr, stdout, "exitCode=" + out.exitCode());
        if (detail.length() > 400) {
            detail = detail.substring(0, 400) + "…";
        }
        throw new BrowserException("Ego Lite 未返回结构化结果：" + detail);
    }

    private JsonNode scanMarker(String stream) {
        if (stream == null || stream.isEmpty()) {
            return null;
        }
        String[] lines = stream.split("\\R");
        for (int i = lines.length - 1; i >= 0; i--) {
            String line = lines[i].strip();
            if (line.startsWith(RESULT_MARKER)) {
                String json = line.substring(RESULT_MARKER.length()).strip();
                try {
                    return mapper.readTree(json);
                } catch (RuntimeException e) {
                    throw new BrowserException("解析 Ego Lite 响应失败：" + e.getMessage());
                }
            }
        }
        return null;
    }

    private Path resolveExecutable() {
        return locateExecutable(HostOs.name(), Path.of(System.getProperty("user.home", ".")), System.getenv(),
            explicitExecutable);
    }

    private EgoProbeResult cacheProbe(EgoProbeResult result) {
        this.cachedProbe = result;
        this.cachedProbeAtMs = System.currentTimeMillis();
        return result;
    }

    private static CommandOutput runProcess(List<String> command, String stdin, Duration timeout)
        throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        Process process = pb.start();
        try {
            if (stdin != null && !stdin.isEmpty()) {
                try (OutputStream os = process.getOutputStream()) {
                    os.write(stdin.getBytes(StandardCharsets.UTF_8));
                    os.flush();
                }
            } else {
                process.getOutputStream().close();
            }
            StringBuilder stdout = new StringBuilder();
            StringBuilder stderr = new StringBuilder();
            Thread outReader = readStreamAsync(process.getInputStream(), stdout);
            Thread errReader = readStreamAsync(process.getErrorStream(), stderr);
            boolean finished = process.waitFor(Math.max(1000L, timeout.toMillis()), TimeUnit.MILLISECONDS);
            if (!finished) {
                ProcessSupport.terminate(process);
                throw new IOException("执行超时（" + timeout.toSeconds() + "s）");
            }
            outReader.join(1000L);
            errReader.join(1000L);
            return new CommandOutput(process.exitValue(), stdout.toString(), stderr.toString());
        } finally {
            if (process.isAlive()) {
                ProcessSupport.terminate(process);
            }
        }
    }

    private static Thread readStreamAsync(InputStream stream, StringBuilder target) {
        Thread thread = new Thread(() -> {
            try (InputStream in = stream) {
                target.append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // 进程终止时流可能已关闭
            }
        }, "pilot-ego-io");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private static String loadTemplate() {
        ClassPathResource res = new ClassPathResource(TEMPLATE_RESOURCE);
        try (InputStream in = res.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("无法加载 Ego Lite 桥接模板：" + TEMPLATE_RESOURCE, e);
        }
    }

    private static Path explicitFromEnvironment() {
        String env = System.getenv("PILOT_EGO_BIN");
        if (env != null && !env.isBlank()) {
            return Path.of(env.strip());
        }
        String prop = System.getProperty("pilot.browser.ego-bin", "");
        return prop.isBlank() ? null : Path.of(prop.strip());
    }

    private static boolean isRunnableFile(Path path) {
        return path != null && Files.isRegularFile(path) && Files.isExecutable(path);
    }

    private static String extractVersionSummary(String stdout) {
        if (stdout == null || stdout.isBlank()) {
            return "unknown";
        }
        List<String> lines = new ArrayList<>();
        for (String line : stdout.split("\\R")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty() && !trimmed.startsWith("[ego-browser:notice]")) {
                lines.add(trimmed);
            }
            if (lines.size() >= 3) {
                break;
            }
        }
        return lines.isEmpty() ? "unknown" : String.join(" · ", lines);
    }

    private static String envIgnoreCase(Map<String, String> env, String key) {
        if (env == null || key == null) {
            return "";
        }
        String exact = env.get(key);
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (key.equalsIgnoreCase(entry.getKey()) && entry.getValue() != null) {
                return entry.getValue();
            }
        }
        return "";
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.strip();
            }
        }
        return "";
    }

    private static String shortHash(String input) {
        int hash = 0x811c9dc5;
        for (int i = 0; i < input.length(); i++) {
            hash ^= input.charAt(i);
            hash *= 0x01000193;
        }
        return Integer.toHexString(hash);
    }
}
