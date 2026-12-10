package com.pilot.server.search;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.runtime.bootstrap.RuntimeEnvironment;
import com.pilot.core.util.HostOs;
import com.pilot.server.config.WebSearchProperties;
import com.pilot.server.runtime.BundledRuntime;
import com.pilot.server.runtime.SourceLayout;
import com.pilot.server.store.PilotDataDir;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Pilot 启动时在本机拉起 SearXNG。
 * 不使用 Docker。源码和虚拟环境放在数据目录，打包时也可以改指到安装目录里的副本。
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class LocalSearchRuntime implements SmartLifecycle {
    /** 进程拉起后等端口可用的上限。 */
    private static final Duration STARTUP_WAIT = Duration.ofSeconds(60);
    /** 拉源码：git clone 或下载压缩包。 */
    private static final Duration SOURCE_FETCH_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration EXTRACT_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration VENV_CREATE_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration BUILD_TOOLS_INSTALL_TIMEOUT = Duration.ofMinutes(5);
    /** 装 requirements.txt 里的全部依赖，网络慢时很久。 */
    private static final Duration DEPENDENCIES_INSTALL_TIMEOUT = Duration.ofMinutes(30);
    private static final Duration PACKAGE_INSTALL_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration IMPORT_CHECK_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration PYTHON_VERSION_CHECK_TIMEOUT = Duration.ofSeconds(15);
    private static final String SETTINGS_RESOURCE = "searxng/settings.yml";
    private static final String MANAGED_HEADER_PREFIX = "# pilot-managed-settings: v";
    private static final int MANAGED_SETTINGS_VERSION = 4;
    private static final String PID_FILE_NAME = "searxng.pid";
    private static final String WINDOWS_SHIM_RESOURCE = "searxng/pwd.py";
    private static final String ARCHIVE_NAME = "searxng.tar.gz";
    /** 小于这个大小的压缩包基本是下载中断留下的残骸。 */
    private static final long MIN_ARCHIVE_BYTES = 1_000_000L;
    private static final List<String> PYTHON_CANDIDATES =
        List.of("/opt/homebrew/opt/python@3.13/bin/python3.13", "/opt/homebrew/opt/python@3.12/bin/python3.12",
            "/usr/local/opt/python@3.12/bin/python3.12", "python3.13", "python3.12", "python3.11");
    /** macOS/Linux 上 python3 常见是指向 3.x 的软链，Windows 的同名命令会拉起商店，所以不放进去。 */
    private static final List<String> POSIX_PYTHON_CANDIDATES = List.of("python3", "python");

    public record RuntimeStatus(boolean localEnabled, boolean managed, boolean running, boolean portOpen,
        boolean settingsUpToDate, String endpoint, String settingsPath, String logPath, String message,
        boolean lazyStandby) {
    }

    private final WebSearchProperties properties;
    private final PilotDataDir dataDir;
    private final Object lifecycleLock = new Object();
    private WebSearchSettings webSearchSettings;
    private BundledRuntime bundledRuntime;
    private volatile boolean lazy;
    private volatile Process process;
    private volatile boolean running;

    @Autowired(required = false)
    public void setWebSearchSettings(WebSearchSettings webSearchSettings) {
        this.webSearchSettings = webSearchSettings;
    }

    @Autowired(required = false)
    public void setBundledRuntime(BundledRuntime bundledRuntime) {
        this.bundledRuntime = bundledRuntime;
    }

    @Autowired(required = false)
    public void setLazy(@Value("${pilot.web-search.lazy:true}") boolean lazy) {
        this.lazy = lazy;
    }

    public boolean isLazy() {
        return lazy;
    }

    @Override
    public void start() {
        synchronized (lifecycleLock) {
            String host = properties.managedHost();
            if (host == null) {
                return;
            }
            var address = new InetSocketAddress(host, properties.endpointUri().getPort());
            if (reuseRunningOrStopOrphanLocked(address)) {
                return;
            }
            if (lazy) {
                log.info("本机 SearXNG 处于按需懒加载模式，首次使用联网搜索时自动准备并启动");
                return;
            }
            startManagedLocked();
        }
    }

    /** 首次真正需要本机 SearXNG 时按需拉起；已在运行或不可托管时快速返回。 */
    public boolean ensureStarted() {
        String host = properties.managedHost();
        if (host == null) {
            return false;
        }
        var address = new InetSocketAddress(host, properties.endpointUri().getPort());
        if (isRunning() && portOpen(address)) {
            return true;
        }
        synchronized (lifecycleLock) {
            if (isRunning() && portOpen(address)) {
                return true;
            }
            return startManagedLocked();
        }
    }

    private boolean reuseRunningOrStopOrphanLocked(InetSocketAddress address) {
        if (!portOpen(address)) {
            return false;
        }
        Path root = managedRoot();
        Path settings = root.resolve("settings.yml");
        Path source = sourceDir();
        if (!isSettingsUpToDate(settings) && stopManagedOrphan(root, source, address)) {
            log.info("检测到旧版 Pilot 托管 SearXNG，已停止并准备按 v{} 配置重新启动", MANAGED_SETTINGS_VERSION);
            return false;
        }
        log.info("{} 已有搜索服务，不再重复启动", properties.endpoint());
        running = true;
        return true;
    }

    private boolean startManagedLocked() {
        stopping = false;
        String host = properties.managedHost();
        if (host == null) {
            return false;
        }
        var address = new InetSocketAddress(host, properties.endpointUri().getPort());
        if (reuseRunningOrStopOrphanLocked(address)) {
            return true;
        }
        Path root = managedRoot();
        Path settings = root.resolve("settings.yml");
        Path source = sourceDir();
        if (bundledRuntime != null && findPython() == null) {
            bundledRuntime.ensurePython();
        }
        try {
            Files.createDirectories(root);
            syncManagedSettings(settings);
            if (Files.isRegularFile(source.resolve("searx").resolve("webapp.py"))) {
                log.info("已有 SearXNG 源码，直接使用：{}", source);
            } else {
                log.info("本机还没有 SearXNG 源码，开始拉取");
                if (!clone(source)) {
                    return false;
                }
            }
            if (stopping) {
                return false;
            }
            Path venv = source.resolve(".venv");
            if (ready(venv)) {
                log.info("依赖已装好，直接启动 SearXNG");
            } else if (!install(source, venv)) {
                return false;
            }
            if (stopping) {
                return false;
            }
            ensureWindowsShim(venv);
            syncThemeStatic(source);
            ProcessBuilder builder = new ProcessBuilder(launchCommand(venv));
            builder.directory(source.toFile());
            builder.environment().put("SEARXNG_SETTINGS_PATH", settings.toAbsolutePath().toString());
            builder.environment().put("SEARXNG_BIND_ADDRESS", address.getHostString());
            builder.environment().put("SEARXNG_PORT", Integer.toString(address.getPort()));
            applyProxyEnvironment(builder);
            Path logFile = root.resolve("searxng.log");
            builder.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile.toFile()));
            builder.redirectErrorStream(true);
            if (stopping) {
                return false;
            }
            process = builder.start();
            if (stopping) {
                stopProcess();
                return false;
            }
            writePidFile(root, process.pid(), address.getPort());
            if (!waitUntilUp(address, STARTUP_WAIT) || !process.isAlive()) {
                log.warn("SearXNG 没有在 {} 起来，日志：{}", properties.endpoint(), logFile);
                stopProcess();
                deletePidFile(root);
                return false;
            }
            running = true;
            log.info("本机搜索已启动：{}/search", properties.endpoint());
            return true;
        } catch (IOException e) {
            log.warn("启动本机搜索失败：{}", e.toString());
            return false;
        }
    }

    private volatile boolean stopping;

    @Override
    public void stop() {
        // 不再抢占可能耗时 45 分钟安装依赖的 lifecycleLock，停机时立即中止子进程并置位停止标志。
        stopping = true;
        Process active = process;
        if (active != null) {
            deletePidFile(managedRoot());
        }
        stopProcess();
        running = false;
    }

    @Override
    public boolean isRunning() {
        Process current = process;
        return running && (current == null || current.isAlive());
    }

    public RuntimeStatus status() {
        String host = properties.managedHost();
        Path root = managedRoot();
        Path settings = root.resolve("settings.yml");
        Path logFile = root.resolve("searxng.log");
        boolean upToDate = isSettingsUpToDate(settings);
        if (host == null) {
            String message = properties.local() ? "当前 SearXNG 地址不是本机回环 HTTP 根地址，由外部服务自行管理"
                : "本机 SearXNG 自动拉起已关闭（pilot.web-search.local=false）";
            return new RuntimeStatus(properties.local(), false, isRunning(), false, upToDate, properties.endpoint(),
                settings.toString(), logFile.toString(), message, false);
        }
        var address = new InetSocketAddress(host, properties.endpointUri().getPort());
        boolean open = portOpen(address);
        Process current = process;
        boolean ownedAlive = current != null && current.isAlive();
        String message;
        boolean standby = false;
        if (ownedAlive && open) {
            message = upToDate ? "本机 SearXNG 运行中（由 Pilot 托管）" : "本机 SearXNG 运行中，但托管配置可升级至 v" + MANAGED_SETTINGS_VERSION;
        } else if (current != null && !current.isAlive() && !open) {
            message = "本机 SearXNG 进程已意外退出，请点击重启或查看日志";
        } else if (open) {
            message = upToDate ? "端口已监听（外部 SearXNG 进程）"
                : "端口由外部 SearXNG 进程占用，且托管配置为旧版；建议停掉旧进程后重启以升级至 v" + MANAGED_SETTINGS_VERSION;
        } else if (lazy) {
            standby = true;
            message = "本机 SearXNG 按需待命（首次联网搜索或点击下方启动按钮时自动准备并启动）";
        } else {
            message = "本机 SearXNG 未运行";
        }
        return new RuntimeStatus(properties.local(), true, isRunning() && open, open, upToDate, properties.endpoint(),
            settings.toString(), logFile.toString(), message, standby);
    }

    /** 同步托管 SearXNG 配置并尝试重启由 Pilot 托管的本机进程。 */
    public RuntimeStatus restart() {
        synchronized (lifecycleLock) {
            String host = properties.managedHost();
            if (host == null) {
                return status();
            }
            Path root = managedRoot();
            Path settings = root.resolve("settings.yml");
            boolean upgraded = false;
            try {
                upgraded = syncManagedSettings(settings);
            } catch (IOException e) {
                log.warn("同步本机 SearXNG 配置失败：{}", e.toString());
                RuntimeStatus current = status();
                return new RuntimeStatus(current.localEnabled(), current.managed(), current.running(),
                    current.portOpen(), current.settingsUpToDate(), current.endpoint(), current.settingsPath(),
                    current.logPath(), "同步配置失败：" + e.getMessage(), current.lazyStandby());
            }
            var address = new InetSocketAddress(host, properties.endpointUri().getPort());
            Path source = sourceDir();
            boolean owned = process != null;
            if (owned) {
                stopProcess();
                deletePidFile(root);
                running = false;
                waitUntilDown(address, Duration.ofSeconds(3));
            } else if (portOpen(address)) {
                if (stopManagedOrphan(root, source, address)) {
                    running = false;
                } else {
                    RuntimeStatus current = status();
                    String msg = (upgraded ? "已更新托管配置（v" + MANAGED_SETTINGS_VERSION + "），但" : "") + "端口 "
                        + address.getPort() + " 当前由外部进程占用，请重启该 SearXNG 进程或重启 Pilot 使其生效";
                    return new RuntimeStatus(current.localEnabled(), current.managed(), current.running(), true,
                        isSettingsUpToDate(settings), current.endpoint(), current.settingsPath(), current.logPath(),
                        msg, false);
                }
            }
            startManagedLocked();
            RuntimeStatus after = status();
            String msg = after.portOpen()
                ? (upgraded ? "已升级配置至 v" + MANAGED_SETTINGS_VERSION + " 并重启本机 SearXNG" : "已重启本机 SearXNG")
                : "重启本机 SearXNG 未成功，请检查日志：" + after.logPath();
            return new RuntimeStatus(after.localEnabled(), after.managed(), after.running(), after.portOpen(),
                after.settingsUpToDate(), after.endpoint(), after.settingsPath(), after.logPath(), msg, false);
        }
    }

    @Override
    public int getPhase() {
        // 比内置 Python/Node 晚一步，好让 SearXNG 用上刚准备好的解释器
        return Integer.MIN_VALUE + 1;
    }

    private Path sourceDir() {
        if (!properties.home().isBlank()) {
            return Path.of(properties.home());
        }
        Path bundled = Path.of(System.getProperty("user.dir", "."), "runtime", "searxng");
        if (Files.isRegularFile(bundled.resolve("searx").resolve("webapp.py"))) {
            return bundled;
        }
        return managedRoot().resolve("src");
    }

    /** 不管 IDE 的工作目录是仓库根还是 pilot-server，都把 SearXNG 放在仓库下的 .pilot。 */
    private Path managedRoot() {
        Path repo = SourceLayout.serverRoot(SourceLayout.workingDirectory());
        if (repo != null) {
            return SourceLayout.localData(repo).resolve("searxng");
        }
        return dataDir.file("searxng");
    }

    /**
     * 同步 Pilot 托管的 SearXNG 配置。
     *
     * <p>文件不存在时直接写入；存在且带有旧版 Pilot 托管头时先备份到 {@code settings.yml.bak} 再升级；
     * 若用户已移除托管头自行定制，则保持原文件不变。
     */
    static boolean syncManagedSettings(Path target) throws IOException {
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        if (Files.notExists(target)) {
            copySettings(target);
            return true;
        }
        String firstLine;
        try (BufferedReader reader = Files.newBufferedReader(target, StandardCharsets.UTF_8)) {
            firstLine = reader.readLine();
        }
        if (!needsManagedUpgrade(firstLine)) {
            return false;
        }
        Path backup = target.resolveSibling(target.getFileName() + ".bak");
        Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING);
        copySettings(target);
        log.info("已自动升级托管 SearXNG 配置至 v{}（旧配置已备份到 {}）", MANAGED_SETTINGS_VERSION, backup);
        return true;
    }

    private static boolean needsManagedUpgrade(String firstLine) {
        if (firstLine == null || firstLine.isBlank()) {
            return true;
        }
        String trimmed = firstLine.strip();
        if (trimmed.startsWith(MANAGED_HEADER_PREFIX)) {
            String rawVersion = trimmed.substring(MANAGED_HEADER_PREFIX.length()).strip();
            try {
                return Integer.parseInt(rawVersion) < MANAGED_SETTINGS_VERSION;
            } catch (NumberFormatException ignored) {
                return true;
            }
        }
        return false;
    }

    static boolean isSettingsUpToDate(Path target) {
        if (target == null || Files.notExists(target)) {
            return false;
        }
        try (BufferedReader reader = Files.newBufferedReader(target, StandardCharsets.UTF_8)) {
            return !needsManagedUpgrade(reader.readLine());
        } catch (IOException e) {
            return false;
        }
    }

    private void applyProxyEnvironment(ProcessBuilder builder) {
        String proxy = webSearchSettings != null ? webSearchSettings.effectiveProxy() : properties.proxy();
        if (proxy == null || proxy.isBlank()) {
            return;
        }
        var env = builder.environment();
        env.put("HTTP_PROXY", proxy);
        env.put("HTTPS_PROXY", proxy);
        env.put("http_proxy", proxy);
        env.put("https_proxy", proxy);
        env.put("NO_PROXY", "127.0.0.1,localhost,::1");
        env.put("no_proxy", "127.0.0.1,localhost,::1");
    }

    private static void waitUntilDown(InetSocketAddress address, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline && portOpen(address)) {
            try {
                Thread.sleep(150);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * 安全停止上次 Pilot 运行遗留在本工作区托管目录下的旧 SearXNG 进程。
     * 仅匹配命令行明确指向本实例 {@code sourceDir} 的 searxng 进程，绝不误杀其他进程。
     */
    private boolean stopManagedOrphan(Path root, Path source, InetSocketAddress address) {
        if (source == null || !Files.isDirectory(source)) {
            return false;
        }
        String normalizedSource = normalizeForMatch(source.toAbsolutePath().normalize().toString());
        List<ProcessHandle> targets = new ArrayList<>();
        long currentPid = ProcessHandle.current().pid();
        Path pidFile = root.resolve(PID_FILE_NAME);
        if (Files.isRegularFile(pidFile)) {
            try {
                String raw = Files.readString(pidFile, StandardCharsets.UTF_8).strip();
                String[] parts = raw.split(":");
                long recorded = Long.parseLong(parts[0]);
                int recordedPort = parts.length > 1 ? Integer.parseInt(parts[1]) : address.getPort();
                if (recorded != currentPid && recordedPort == address.getPort()) {
                    ProcessHandle.of(recorded).filter(ProcessHandle::isAlive)
                        .filter(h -> matchesManagedProcess(h, normalizedSource)).ifPresent(targets::add);
                }
            } catch (IOException | NumberFormatException ignored) {
                // 忽略损坏的 pid 文件
            }
        }
        if (targets.isEmpty()
            && address.getPort() == com.pilot.core.tool.search.WebSearchTool.DEFAULT_ENDPOINT.getPort()) {
            ProcessHandle.allProcesses().filter(ProcessHandle::isAlive).filter(h -> h.pid() != currentPid)
                .filter(h -> matchesManagedProcess(h, normalizedSource)).forEach(targets::add);
        }
        if (targets.isEmpty()) {
            return false;
        }
        for (ProcessHandle target : targets) {
            List<ProcessHandle> children = target.descendants().toList();
            target.destroy();
            children.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroy);
        }
        waitUntilDown(address, Duration.ofSeconds(4));
        if (portOpen(address)) {
            for (ProcessHandle target : targets) {
                if (target.isAlive()) {
                    target.destroyForcibly();
                }
            }
            waitUntilDown(address, Duration.ofSeconds(2));
        }
        deletePidFile(root);
        return !portOpen(address);
    }

    static boolean matchesManagedProcess(ProcessHandle handle, String normalizedSource) {
        StringBuilder joined = new StringBuilder();
        handle.info().command().ifPresent(c -> joined.append(c).append(' '));
        handle.info().commandLine().ifPresent(c -> joined.append(c).append(' '));
        handle.info().arguments().ifPresent(args -> {
            for (String arg : args) {
                joined.append(arg).append(' ');
            }
        });
        String cmd = normalizeForMatch(joined.toString());
        return !normalizedSource.isEmpty() && cmd.contains(normalizedSource)
            && (cmd.contains("searxng-run") || cmd.contains("searx.webapp"));
    }

    private static String normalizeForMatch(String path) {
        return path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
    }

    private static void writePidFile(Path root, long pid, int port) {
        try {
            Files.writeString(root.resolve(PID_FILE_NAME), pid + ":" + port, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // PID 文件仅用于跨重启识别旧托管进程，写失败不影响主流程
        }
    }

    private static void deletePidFile(Path root) {
        try {
            Files.deleteIfExists(root.resolve(PID_FILE_NAME));
        } catch (IOException ignored) {
            // 忽略删除失败
        }
    }

    private static void copySettings(Path target) throws IOException {
        try (InputStream in = new ClassPathResource(SETTINGS_RESOURCE).getInputStream()) {
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private boolean clone(Path source) {
        log.info("第一次使用，正在下载 SearXNG 到 {}", source);
        if (source.getParent() != null) {
            try {
                Files.createDirectories(source.getParent());
            } catch (IOException e) {
                log.warn("创建搜索目录失败：{}", e.toString());
                return false;
            }
        }
        deleteTree(source);
        if (HostOs.isWindows()) {
            // 仓库里有 "...conf:socket" 这种 NTFS 不认的文件名，git checkout 必然失败，别浪费时间
            log.info("Windows 上跳过 git clone（SearXNG 仓库含非法文件名），直接用压缩包");
        } else if (gitClone(source)) {
            return true;
        }
        if (stopping) {
            return false;
        }
        deleteTree(source);
        String officialArchiveUrl = "https://github.com/searxng/searxng/archive/refs/heads/master.tar.gz";
        log.info("改从官方压缩包下载：{}", officialArchiveUrl);
        if (downloadArchive(officialArchiveUrl, source)) {
            return true;
        }
        deleteTree(source);
        log.warn("下载 SearXNG 失败（已禁用未校验第三方镜像）。请确认可访问 GitHub 或手工放置源码到 runtime/searxng");
        return false;
    }

    /**
     * 先克隆到同级临时目录再挪过去。直接 clone 到 source 时，网络中断会留下半截目录，
     * 而 Windows 上 git 子进程可能还占着 .git，删不干净，下次启动就会一直撞在“目录已存在”。
     */
    private boolean gitClone(Path source) {
        Path temp = source.getParent().resolve("clone");
        deleteTree(temp);
        int code = run(Path.of(System.getProperty("user.dir", ".")), SOURCE_FETCH_TIMEOUT, "git", "-c",
            "http.version=HTTP/1.1", "clone", "--depth", "1", "https://github.com/searxng/searxng.git",
            temp.toString());
        boolean ok = code == 0 && Files.isRegularFile(temp.resolve("searx").resolve("webapp.py"));
        if (ok) {
            ok = moveInto(temp, source);
        }
        deleteTree(temp);
        return ok;
    }

    private boolean downloadArchive(String url, Path source) {
        Path parent = source.getParent();
        try {
            Files.createDirectories(parent);
        } catch (IOException e) {
            return false;
        }
        Path unpack = parent.resolve("unpack");
        Path extracted = unpack.resolve("searxng-master");
        // 上次已经解压好但没搬过去的源码，网络不顺时直接复用，省一次下载
        if (Files.isRegularFile(extracted.resolve("searx").resolve("webapp.py"))) {
            log.info("复用上次已解压的源码 {}", extracted);
            if (moveInto(extracted, source)) {
                deleteTree(unpack);
                return true;
            }
        }
        Path tar = parent.resolve(ARCHIVE_NAME);
        if (usableArchive(tar)) {
            log.info("复用已下载的压缩包 {}", tar);
        } else {
            int code = run(parent, SOURCE_FETCH_TIMEOUT, "curl", "-fL", "--retry", "2", "--connect-timeout", "20",
                "--max-time", "300", "-o", tar.toString(), url);
            if (code != 0 || !usableArchive(tar)) {
                // 半截文件留着只会让下一次误以为是下载好了
                try {
                    Files.deleteIfExists(tar);
                } catch (IOException ignored) {
                    // 删不掉就算了，下次按大小校验也会重新下载
                }
                return false;
            }
        }
        deleteTree(unpack);
        try {
            Files.createDirectories(unpack);
        } catch (IOException e) {
            return false;
        }
        // 仓库里 utils/templates 下的 httpd/nginx 站点模板含 "xxx:socket"，NTFS 建不出来，
        // 而且这些模板跟运行无关，直接跳过
        List<String> extractCmd = tarExtractCommand(parent, tar, unpack);
        int code = run(parent, EXTRACT_TIMEOUT, extractCmd.toArray(String[]::new));
        // 少数文件解不出来不影响运行，只要 webapp.py 在就继续
        if (!Files.isRegularFile(extracted.resolve("searx").resolve("webapp.py"))) {
            log.warn("解压 SearXNG 源码失败（tar 退出码 {}）", code);
            return false;
        }
        if (!moveInto(extracted, source)) {
            return false;
        }
        deleteTree(unpack);
        try {
            Files.deleteIfExists(tar);
        } catch (IOException ignored) {
            // 压缩包留着也不影响运行
        }
        return true;
    }

    /** 下载中途断掉会留下 0 字节或半截文件，按大小和 gzip 头判断能不能直接用。 */
    private static boolean usableArchive(Path tar) {
        try {
            if (!Files.isRegularFile(tar) || Files.size(tar) < MIN_ARCHIVE_BYTES) {
                return false;
            }
            byte[] head = new byte[2];
            try (InputStream in = Files.newInputStream(tar)) {
                if (in.read(head) != 2) {
                    return false;
                }
            }
            return (head[0] & 0xFF) == 0x1F && (head[1] & 0xFF) == 0x8B;
        } catch (IOException e) {
            return false;
        }
    }

    /** 把下载好的源码放到 source。目录被占用导致 move 失败时退化成逐文件复制。 */
    private boolean moveInto(Path from, Path to) {
        deleteTree(to);
        try {
            if (to.getParent() != null) {
                Files.createDirectories(to.getParent());
            }
            Files.move(from, to);
            return true;
        } catch (IOException e) {
            log.info("移动到 {} 失败（{}），改为复制", to, e.toString());
        }
        return copyTree(from, to);
    }

    private static boolean copyTree(Path from, Path to) {
        return copyDir(from, to) && Files.isRegularFile(to.resolve("searx").resolve("webapp.py"));
    }

    private static boolean copyDir(Path from, Path to) {
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path path : walk.toList()) {
                Path target = to.resolve(from.relativize(path).toString());
                if (Files.isDirectory(path)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            return true;
        } catch (IOException e) {
            log.warn("复制 {} 失败：{}", from, e.toString());
            return false;
        }
    }

    private static void deleteTree(Path root) {
        if (root == null || Files.notExists(root)) {
            return;
        }
        // 刚被杀掉的 git 子进程可能还占着 .git，等一会儿重试几次
        for (int attempt = 0; attempt < 3; attempt++) {
            try (Stream<Path> walk = Files.walk(root)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException e) {
                        try {
                            path.toFile().setWritable(true);
                            Files.deleteIfExists(path);
                        } catch (IOException | RuntimeException ignored) {
                            // 这一轮删不掉，下一轮再试
                        }
                    }
                });
            } catch (IOException ignored) {
                // 目录不存在或正在被占用
            }
            if (Files.notExists(root)) {
                return;
            }
            try {
                Thread.sleep(800L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        log.warn("清理 {} 失败，目录可能仍被占用", root);
    }

    private boolean install(Path source, Path venv) {
        if (!Files.isRegularFile(venvPython(venv))) {
            String python = findPython();
            if (python == null) {
                log.warn("没有找到 Python 3.11 或更高版本，本机搜索起不来");
                return false;
            }
            log.info("第一次使用，正在用 {} 创建虚拟环境，随后安装依赖，可能要几分钟", python);
            if (run(source, VENV_CREATE_TIMEOUT, python, "-m", "venv", venv.toString()) != 0) {
                log.warn("创建虚拟环境失败");
                return false;
            }
        } else {
            log.info("虚拟环境还在，只补装缺的依赖");
        }
        String pip = venvPython(venv).toString();
        // Python 3.12 的 venv 不再自带 setuptools，缺了它 --no-build-isolation 直接报错
        if (run(source, BUILD_TOOLS_INSTALL_TIMEOUT, pip, "-m", "pip", "install", "--upgrade", "setuptools",
            "wheel") != 0) {
            log.warn("安装 setuptools/wheel 失败");
            return false;
        }
        if (run(source, DEPENDENCIES_INSTALL_TIMEOUT, pip, "-m", "pip", "install", "-r", "requirements.txt") != 0) {
            log.warn("安装 SearXNG 依赖失败");
            return false;
        }
        if (run(source, PACKAGE_INSTALL_TIMEOUT, pip, "-m", "pip", "install", "--use-pep517", "--no-build-isolation",
            "-e", ".") != 0
            // 构建隔离模式下 pip 会自己拉构建依赖，再给一次机会
            && run(source, PACKAGE_INSTALL_TIMEOUT, pip, "-m", "pip", "install", "-e", ".") != 0) {
            log.warn("安装 SearXNG 失败");
            return false;
        }
        if (run(source, IMPORT_CHECK_TIMEOUT, pip, "-c", "import searx") != 0) {
            log.warn("SearXNG 装上了但导入不了，等下次启动重装");
            return false;
        }
        markReady(venv);
        return true;
    }

    /**
     * Windows 上 searx/webutils.py 用 os.sep 拼静态文件列表（"themes\\simple\\x.css"），
     * 而模板传的是 "themes/simple/x.css"，匹配不上就退回 /static/x.css，结果全是 404、页面没样式。
     * 把主题产物再放一份到 static 根目录，正好接住这条回退路径。
     */
    private void syncThemeStatic(Path source) {
        if (!HostOs.isWindows()) {
            return;
        }
        Path staticRoot = source.resolve("searx").resolve("static");
        Path theme = staticRoot.resolve("themes").resolve("simple");
        if (!Files.isDirectory(theme)
            || sameContent(theme.resolve("manifest.json"), staticRoot.resolve("manifest.json"))) {
            return;
        }
        try (Stream<Path> children = Files.list(theme)) {
            for (Path child : children.toList()) {
                Path target = staticRoot.resolve(child.getFileName().toString());
                deleteTree(target);
                if (Files.isDirectory(child)) {
                    copyDir(child, target);
                } else {
                    Files.copy(child, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
            log.info("已把主题静态资源同步到 {}", staticRoot);
        } catch (IOException e) {
            log.warn("同步主题静态资源失败：{}", e.toString());
        }
    }

    private static boolean sameContent(Path a, Path b) {
        try {
            return Files.isRegularFile(a) && Files.isRegularFile(b) && Files.size(a) == Files.size(b)
                && java.util.Arrays.equals(Files.readAllBytes(a), Files.readAllBytes(b));
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Windows 上没有 pwd 模块，而 searx/valkeydb.py 顶层就 import 它，不补一个整个服务都导入不了。
     * 放在 site-packages 里，pip 升级依赖也不会清掉。
     */
    private void ensureWindowsShim(Path venv) {
        if (!HostOs.isWindows()) {
            return;
        }
        Path sitePackages = venv.resolve("Lib").resolve("site-packages");
        if (!Files.isDirectory(sitePackages)) {
            return;
        }
        Path target = sitePackages.resolve("pwd.py");
        try (InputStream in = new ClassPathResource(WINDOWS_SHIM_RESOURCE).getInputStream()) {
            byte[] content = in.readAllBytes();
            if (Files.isRegularFile(target) && Files.size(target) == content.length) {
                return;
            }
            Files.copy(new java.io.ByteArrayInputStream(content), target, StandardCopyOption.REPLACE_EXISTING);
            log.info("已写入 Windows 兼容模块 {}", target);
        } catch (IOException e) {
            log.warn("写入 Windows 兼容模块失败：{}", e.toString());
        }
    }

    /** 装好一次就留个标记，下次启动不再重复跑 pip。 */
    private static void markReady(Path venv) {
        try {
            Files.writeString(marker(venv), "ok");
        } catch (IOException e) {
            log.warn("写安装标记失败：{}", e.toString());
        }
    }

    private static Path marker(Path venv) {
        return venv.resolve(".pilot-ready");
    }

    private static boolean ready(Path venv) {
        return Files.isRegularFile(venvPython(venv)) && Files.isRegularFile(marker(venv));
    }

    /** 优先用 pip 生成的入口脚本；没生成时退回模块入口，避免白装一遍。 */
    private static List<String> launchCommand(Path venv) {
        Path script = runner(venv);
        if (Files.isRegularFile(script)) {
            return List.of(script.toString());
        }
        return List.of(venvPython(venv).toString(), "-m", "searx.webapp");
    }

    static List<String> tarExtractCommand(Path parent, Path tar, Path unpack) {
        String archiveArg = tar.startsWith(parent) ? parent.relativize(tar).toString() : tar.getFileName().toString();
        String unpackArg =
            unpack.startsWith(parent) ? parent.relativize(unpack).toString() : unpack.getFileName().toString();
        return List.of("tar", "-xzf", archiveArg, "-C", unpackArg, "--exclude=*sites-available*",
            "--exclude=*sites-enabled*");
    }

    private String findPython() {
        List<String> candidates = new ArrayList<>();
        String[] files =
            HostOs.isWindows() ? new String[] {"python.exe", "python3.exe", "py.exe"} : new String[] {"python3"};
        ExecutablePath.candidates(ExecutablePath.directories(RuntimeEnvironment.bundledBinPath()), files)
            .filter(LocalSearchRuntime::usablePythonPath).map(Path::toString).forEach(candidates::add);
        if (!properties.python().isBlank()) {
            candidates.add(properties.python());
        }
        ExecutablePath.candidates(ExecutablePath.directories(ExecutablePath.inherited(System.getenv())), files)
            .filter(LocalSearchRuntime::usablePythonPath).map(Path::toString).forEach(candidates::add);
        candidates.addAll(PYTHON_CANDIDATES);
        if (HostOs.isWindows()) {
            candidates.addAll(List.of("python.exe", "py.exe"));
        }
        if (!HostOs.isWindows()) {
            candidates.addAll(POSIX_PYTHON_CANDIDATES);
        }
        for (String candidate : candidates) {
            if (supported(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    static boolean usablePythonPath(Path path) {
        if (!Files.isRegularFile(path)) {
            return false;
        }
        String normalized = path.toString().replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
        return !normalized.contains("/windowsapps/") || sizeNonzero(path);
    }

    private static boolean sizeNonzero(Path path) {
        try {
            return Files.size(path) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean supported(String python) {
        return run(Path.of(System.getProperty("user.dir", ".")), PYTHON_VERSION_CHECK_TIMEOUT, python, "-c",
            "import sys; raise SystemExit(0 if sys.version_info >= (3, 11) else 1)") == 0;
    }

    private static int run(Path directory, Duration timeout, String... command) {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(directory.toFile());
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        builder.redirectErrorStream(true);
        Process process = null;
        java.util.concurrent.FutureTask<byte[]> outputTask = null;
        try {
            process = builder.start();
            process.getOutputStream().close();
            Process started = process;
            outputTask = new java.util.concurrent.FutureTask<>(
                () -> ProcessSupport.readBoundedBytes(started.getInputStream(), 256 * 1024));
            Thread.startVirtualThread(outputTask);
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                ProcessSupport.terminate(process);
                log.warn("命令超时：{}", String.join(" ", command));
                return -1;
            }
            byte[] output = outputTask.get(5, TimeUnit.SECONDS);
            int code = process.exitValue();
            if (code != 0) {
                String text = ProcessSupport.decode(output).strip();
                if (text.length() > 1200) {
                    text = text.substring(text.length() - 1200);
                }
                log.warn("命令退出 {}：{}{}", code, String.join(" ", command), text.isEmpty() ? "" : "\n" + text);
            }
            return code;
        } catch (IOException | java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            return -1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
        } finally {
            if (process != null && process.isAlive()) {
                ProcessSupport.terminate(process);
            }
            if (outputTask != null) {
                outputTask.cancel(true);
            }
        }
    }

    private void stopProcess() {
        Process current = process;
        process = null;
        if (current == null) {
            return;
        }
        // 先记下子孙进程，父进程一退它们就成孤儿了，Windows 上还会占着源码目录的文件
        List<ProcessHandle> children = current.descendants().toList();
        current.destroy();
        try {
            if (!current.waitFor(5, TimeUnit.SECONDS)) {
                current.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            current.destroyForcibly();
        }
        children.stream().filter(ProcessHandle::isAlive).forEach(ProcessHandle::destroyForcibly);
    }

    private static boolean waitUntilUp(InetSocketAddress address, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (portOpen(address)) {
                return true;
            }
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return portOpen(address);
    }

    static boolean portOpen(InetSocketAddress address) {
        try (SocketChannel channel = SocketChannel.open()) {
            channel.socket().connect(address, 400);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static Path venvPython(Path venv) {
        Path windows = venv.resolve("Scripts").resolve("python.exe");
        if (Files.isRegularFile(windows)) {
            return windows;
        }
        return venv.resolve("bin").resolve("python3");
    }

    private static Path runner(Path venv) {
        Path windows = venv.resolve("Scripts").resolve("searxng-run.exe");
        if (Files.isRegularFile(windows)) {
            return windows;
        }
        return venv.resolve("bin").resolve("searxng-run");
    }
}
