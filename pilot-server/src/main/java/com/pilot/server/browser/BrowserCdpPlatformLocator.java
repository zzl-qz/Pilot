package com.pilot.server.browser;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.pilot.core.util.HostOs;

import lombok.extern.slf4j.Slf4j;

/**
 * 跨平台本机浏览器定位协作者：枚举 Windows/macOS/Linux 的 DevToolsActivePort 与 Chrome/Edge/Brave/Chromium 可执行路径。
 */
@Slf4j
final class BrowserCdpPlatformLocator {

    private BrowserCdpPlatformLocator() {
    }

    /** 按操作系统枚举本机主流 Chromium 系浏览器的 DevToolsActivePort 标准位置 */
    static List<Path> devToolsActivePortFiles(String osName, Path userHome, Map<String, String> environment,
        Path browserHomeDir) {
        Set<Path> files = new LinkedHashSet<>();
        // 优先查 Pilot 自己启动的调试窗口，再去各浏览器默认目录找。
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
            // Windows 的本地应用目录可以改位置，优先用系统给的路径。
            String localAppData = envIgnoreCase(environment, "LOCALAPPDATA");
            Path base = nonBlank(localAppData) ? Path.of(localAppData) : home.resolve("AppData").resolve("Local");
            files.add(base.resolve("Google").resolve("Chrome").resolve("User Data").resolve("DevToolsActivePort"));
            files.add(base.resolve("Microsoft").resolve("Edge").resolve("User Data").resolve("DevToolsActivePort"));
            files.add(base.resolve("BraveSoftware").resolve("Brave-Browser").resolve("User Data")
                .resolve("DevToolsActivePort"));
            files.add(base.resolve("Chromium").resolve("User Data").resolve("DevToolsActivePort"));
        } else {
            // Linux 下既要看用户改过的配置目录，也要看 Snap 单独存放的数据。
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

    /** 读取 DevToolsActivePort 首行合法端口号，无效或越界返回 -1 */
    static int parseDevToolsActivePort(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return -1;
        }
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            // 第一行才是端口，后面的调试地址不参与解析。
            String firstLine = reader.readLine();
            if (firstLine == null || firstLine.isBlank()) {
                return -1;
            }
            int port = Integer.parseInt(firstLine.strip());
            return port >= BrowserCdpDiscovery.MIN_CDP_PORT && port <= BrowserCdpDiscovery.MAX_CDP_PORT ? port : -1;
        } catch (IOException | NumberFormatException e) {
            log.debug("忽略无效的 DevToolsActivePort 文件（{}）：{}", file, e.getMessage());
            return -1;
        }
    }

    /** 按操作系统枚举本机 Chrome/Edge/Brave/Chromium 标准可执行路径候选列表 */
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

    /** 在当前宿主机上解析首个真实存在且可执行的浏览器二进制 */
    static Path resolveLocalBrowserExecutable() {
        for (Path candidate : localBrowserExecutableCandidates(HostOs.name(), System.getenv())) {
            if (Files.isRegularFile(candidate) && (HostOs.isWindows() || Files.isExecutable(candidate))) {
                return candidate;
            }
        }
        return null;
    }

    /** 以丢弃输出的方式分离启动本机调试浏览器进程 */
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

    /** 浏览器可能装给整台机器，也可能只装给当前用户。 */
    private static void addWindowsBrowserCandidates(Set<Path> candidates, Map<String, String> environment) {
        List<String> roots = new ArrayList<>();
        for (String key : List.of("ProgramFiles", "ProgramFiles(x86)", "LOCALAPPDATA")) {
            String value = envIgnoreCase(environment, key);
            if (nonBlank(value)) {
                roots.add(value.strip());
            }
        }
        // 先按浏览器顺序挑，再逐个试它可能在的安装目录。
        String[][] relativePaths =
            {{"Google", "Chrome", "Application", "chrome.exe"}, {"Microsoft", "Edge", "Application", "msedge.exe"},
                {"BraveSoftware", "Brave-Browser", "Application", "brave.exe"}};
        for (String[] rel : relativePaths) {
            for (String root : roots) {
                candidates.add(Path.of(root, rel));
            }
        }
    }

    /** 先找 PATH 里的可执行文件，再补上常见的系统安装目录。 */
    private static void addLinuxBrowserCandidates(Set<Path> candidates, Map<String, String> environment) {
        Set<Path> dirs = new LinkedHashSet<>();
        addPathDirs(dirs, envIgnoreCase(environment, "PATH"));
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

    private static void addPathDirs(Set<Path> dirs, String pathEnv) {
        if (!nonBlank(pathEnv)) return;
        for (String part : pathEnv.split(":")) {
            if (!nonBlank(part)) continue;
            dirs.add(Path.of(part.strip()));
        }
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }

    /** 环境变量名字的大小写可能和代码里写的不一样。 */
    private static String envIgnoreCase(Map<String, String> env, String key) {
        if (env == null || env.isEmpty()) {
            return null;
        }
        String direct = env.get(key);
        if (direct != null) {
            return direct;
        }
        // 存在同名不同大小写的键时，优先采用前面精确匹配的值。
        for (Map.Entry<String, String> entry : env.entrySet()) {
            if (key.equalsIgnoreCase(entry.getKey())) {
                return entry.getValue();
            }
        }
        return null;
    }
}
