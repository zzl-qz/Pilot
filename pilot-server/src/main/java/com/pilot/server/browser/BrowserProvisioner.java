package com.pilot.server.browser;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.core.io.ClassPathResource;

import com.pilot.core.browser.PlaywrightBackend;
import com.pilot.core.exec.ProcessSupport;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.runtime.bootstrap.RuntimeEnvironment;
import com.pilot.core.util.HostOs;
import com.pilot.server.runtime.NpmInstall;
import com.pilot.server.runtime.RuntimeMirrors;
import com.pilot.server.runtime.SourceLayout;

import lombok.extern.slf4j.Slf4j;

/**
 * 浏览器 sidecar 脚本释放、playwright-core/Chromium 依赖安装以及跨平台 Node.js 与桌面会话探测工具。
 * sidecar 依赖模块列表统一复用 {@link PlaywrightBackend#SIDECAR_SUPPORT_FILES}，杜绝多处清单漂移。
 */
@Slf4j
final class BrowserProvisioner {

    static final String PLAYWRIGHT_VERSION = "1.64.1"; // 锁定的 playwright-core 版本
    static final String SCRIPT_NAME = "browser-sidecar.mjs"; // 释放后的主 sidecar 脚本名

    private static final String SCRIPT_RESOURCE = "browser/browser-sidecar.mjs"; // 类路径资源位置
    private static final Duration NPM_INSTALL_TIMEOUT = Duration.ofMinutes(5); // npm 安装超时
    private static final Duration CHROMIUM_INSTALL_TIMEOUT = Duration.ofMinutes(15); // Chromium 下载超时
    private static final Pattern SEMVER_SPLIT = Pattern.compile("[.-]"); // 语义化版本号切分

    @FunctionalInterface
    interface CommandRunner {
        int run(Path home, Path node, Duration timeout, List<String> command, Map<String, String> environment);
    }

    private BrowserProvisioner() {
    }

    /** 安装指定版本的 playwright-core（主源失败时自动按备用 npm 源重试） */
    static boolean installPlaywright(Path home, Path node, RuntimeMirrors mirrors, CommandRunner runner) {
        Path npm = sibling(node, "npm");
        if (npm == null) {
            log.warn("没有找到 npm，无法安装 playwright-core");
            return false;
        }
        log.info("第一次使用浏览器验证，正在安装 playwright-core@{}", PLAYWRIGHT_VERSION);
        List<String> command = NpmInstall.command(npm, List.of("--omit=dev"));
        // 先用默认源，安装命令返回成功还得确认依赖目录真的存在。
        for (Map<String, String> environment : mirrors.npmAttempts(Map.of())) {
            if (runner.run(home, node, NPM_INSTALL_TIMEOUT, command, environment) == 0
                && Files.isDirectory(home.resolve("node_modules").resolve("playwright-core"))) {
                return true;
            }
            if (environment.isEmpty()) {
                log.info("首次安装未成功，使用备用 npm 源重试");
            }
        }
        return false;
    }

    /** 下载内置 Chromium 二进制（失败时回落备用镜像重试） */
    static boolean installChromium(Path home, Path node, Path browsers, RuntimeMirrors mirrors, CommandRunner runner) {
        Path cli = home.resolve("node_modules").resolve("playwright-core").resolve("cli.js");
        if (!Files.isRegularFile(cli)) {
            return false;
        }
        log.info("本机没有可用的浏览器，正在下载内置 Chromium（完整版约 400MB，仅此一次，落盘 {}）", browsers);
        List<String> command = List.of(node.toString(), cli.toString(), "install", "chromium", "--no-shell");
        Map<String, String> base = new LinkedHashMap<>();
        // 下载和检查都指向同一个浏览器目录，重试换镜像也不换位置。
        base.put("PLAYWRIGHT_BROWSERS_PATH", browsers.toString());
        if (runner.run(home, node, CHROMIUM_INSTALL_TIMEOUT, command, base) == 0 && hasChromium(browsers)) {
            return true;
        }
        log.info("首次下载未成功，使用备用 Chromium 镜像重试");
        Map<String, String> mirror = new LinkedHashMap<>(base);
        mirror.putAll(mirrors.chromiumEnvironment());
        return runner.run(home, node, CHROMIUM_INSTALL_TIMEOUT, command, mirror) == 0 && hasChromium(browsers);
    }

    /** 检查指定 browsers 目录下是否已有已解压的 chromium-* 目录 */
    static boolean hasChromium(Path browsers) {
        if (!Files.isDirectory(browsers)) {
            return false;
        }
        try (Stream<Path> entries = Files.list(browsers)) {
            return entries
                .anyMatch(path -> Files.isDirectory(path) && path.getFileName().toString().startsWith("chromium-"));
        } catch (IOException e) {
            return false;
        }
    }

    /** 未显式配置 browserHome 且处于源码仓库内时，尝试只读复用主仓库的 .pilot/browser 依赖 */
    static Path sharedRepositoryRuntime(BrowserHome browserHome, Path home, Path workingDirectory) {
        // 用户指定过目录就尊重这个选择，别再去复用仓库里的安装。
        if (browserHome.explicitlyConfigured() || workingDirectory == null) {
            return null;
        }
        Path root = SourceLayout.serverRoot(workingDirectory);
        if (root == null) {
            return null;
        }
        Path candidate = SourceLayout.localData(root).resolve("browser").toAbsolutePath().normalize();
        Path normalizedHome = home.toAbsolutePath().normalize();
        if (candidate.equals(normalizedHome)) {
            return null;
        }
        // 只有已经装好依赖的目录才值得复用。
        return Files.isDirectory(candidate.resolve("node_modules").resolve("playwright-core")) ? candidate : null;
    }

    /** 解析 Chromium 落盘路径：显式配置优先，否则回落到 home/browsers */
    static Path browsersPath(Path home, String browsersDir) {
        if (browsersDir == null || browsersDir.isEmpty()) {
            return home.resolve("browsers");
        }
        Path configured = Path.of(browsersDir);
        return configured.isAbsolute() ? configured.normalize()
            : SourceLayout.workingDirectory().resolve(configured).normalize();
    }

    /** 执行依赖安装命令并将日志写入 home/install.log */
    static int runCommand(Path home, Path node, Duration timeout, List<String> command,
        Map<String, String> environment) {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(home.toFile());
        String path = builder.environment().getOrDefault("PATH", "");
        builder.environment().put("PATH", node.getParent() + File.pathSeparator + path);
        RuntimeMirrors.applyEnvironment(builder.environment(), environment);
        return ProcessSupport.runLogged(builder, home.resolve("install.log"), timeout, log);
    }

    /** 将打包在 classpath 中的 sidecar 主脚本及支撑模块按需同步到目标目录 */
    static void writeSidecarScripts(Path script) throws IOException {
        for (String name : PlaywrightBackend.SIDECAR_SUPPORT_FILES) {
            writeSupportScript(script, name);
        }
        byte[] bundled;
        try (InputStream in = new ClassPathResource(SCRIPT_RESOURCE).getInputStream()) {
            bundled = in.readAllBytes();
        }
        if (Files.isRegularFile(script) && Arrays.equals(Files.readAllBytes(script), bundled)) return;
        Files.copy(new ByteArrayInputStream(bundled), script, StandardCopyOption.REPLACE_EXISTING);
    }

    /** 包里的辅助脚本有变化才重写，内容没变就保留已有文件。 */
    private static void writeSupportScript(Path script, String name) throws IOException {
        Path target = script.resolveSibling(name);
        try (InputStream input = new ClassPathResource("browser/" + name).getInputStream()) {
            byte[] bytes = input.readAllBytes();
            if (Files.isRegularFile(target) && Arrays.equals(Files.readAllBytes(target), bytes)) return;
            Files.write(target, bytes);
        }
    }

    /** 按需写入固定版本的 sidecar package.json */
    static void writePackageJson(Path home) throws IOException {
        String json = """
            {
              "name": "pilot-browser-sidecar",
              "private": true,
              "type": "module",
              "dependencies": {
                "playwright-core": "%s"
              }
            }
            """.formatted(PLAYWRIGHT_VERSION);
        // 固定运行时依赖版本，内容一致时别反复改写配置文件。
        Path file = home.resolve("package.json");
        if (Files.isRegularFile(file) && Files.readString(file).equals(json)) {
            return;
        }
        Files.writeString(file, json, StandardCharsets.UTF_8);
    }

    /** 基于操作系统原生信号判断当前是否拥有交互式桌面会话 */
    static boolean desktopAvailable(String osName, Map<String, String> environment) {
        Map<String, String> env = environment == null ? Map.of() : environment;
        if (HostOs.isWindows(osName)) {
            String session = env.get("SESSIONNAME");
            return !"Services".equalsIgnoreCase(session) && !"Service".equalsIgnoreCase(session);
        }
        if (HostOs.isMac(osName)) {
            return !nonBlank(env.get("SSH_CONNECTION")) && !nonBlank(env.get("SSH_TTY"));
        }
        return nonBlank(env.get("DISPLAY")) || nonBlank(env.get("WAYLAND_DISPLAY"));
    }

    /** 按内置运行时 -> PATH -> 版本管理器 -> 系统默认路径优先级查找本机 Node.js */
    static Path findNode() {
        String rawHome = System.getProperty("user.home", "");
        Path userHome = nonBlank(rawHome) ? Path.of(rawHome) : null;
        return findNode(RuntimeEnvironment.bundledBinPath(), System.getenv(), userHome, HostOs.isWindows());
    }

    /** 找 Node 时先用随应用带来的版本，再看 PATH，最后查常见安装位置。 */
    static Path findNode(String bundledBinPath, Map<String, String> environment, Path userHome, boolean windows) {
        Map<String, String> env = environment == null ? Map.of() : environment;
        var bundled = ExecutablePath.directories(bundledBinPath);
        var inherited = ExecutablePath.directories(env.get("PATH"));
        List<Path> platformFallback = new ArrayList<>();
        // 从桌面图标启动时可能没读到终端里的 PATH，补查版本管理器的目录。
        addVersionManagerCandidates(platformFallback, env, userHome, windows);
        if (windows) {
            addIfNonBlank(platformFallback, env.get("ProgramFiles"), "nodejs");
            addIfNonBlank(platformFallback, env.get("ProgramFiles(x86)"), "nodejs");
            addIfNonBlank(platformFallback, env.get("LOCALAPPDATA"), "Programs", "nodejs");
        } else {
            platformFallback.add(Path.of("/opt/homebrew/bin"));
            platformFallback.add(Path.of("/usr/local/bin"));
            platformFallback.add(Path.of("/usr/bin"));
        }
        return executable(Stream.concat(Stream.concat(bundled, inherited), platformFallback.stream()), "node", windows);
    }

    /** 不同版本管理器放默认版本和可执行文件的地方不一样。 */
    private static void addVersionManagerCandidates(List<Path> target, Map<String, String> env, Path userHome,
        boolean windows) {
        addIfNonBlank(target, env.get("VOLTA_HOME"), "bin");
        addIfNonBlank(target, env.get("MISE_DATA_DIR"), "shims");
        // Windows 的安装目录和切换版本用的链接要单独找。
        if (windows) {
            addIfNonBlank(target, env.get("LOCALAPPDATA"), "Volta", "bin");
            addIfNonBlank(target, env.get("NVM_SYMLINK"));
            addIfNonBlank(target, env.get("LOCALAPPDATA"), "mise", "shims");
            if (nonBlank(env.get("NVM_HOME"))) {
                addNewestVersionDirs(target, Path.of(env.get("NVM_HOME")), "");
            }
            addIfNonBlank(target, env.get("FNM_DIR"), "aliases", "default");
            if (userHome != null) {
                target.add(userHome.resolve(".volta").resolve("bin"));
                target.add(userHome.resolve(".fnm").resolve("aliases").resolve("default"));
                target.add(userHome.resolve(".mise").resolve("shims"));
            }
            return;
        }
        // 先看用户选中的版本，再找机器上装过的其他版本。
        if (nonBlank(env.get("FNM_DIR"))) {
            Path fnmDir = Path.of(env.get("FNM_DIR"));
            target.add(fnmDir.resolve("current").resolve("bin"));
            target.add(fnmDir.resolve("aliases").resolve("default").resolve("bin"));
            addNewestVersionDirs(target, fnmDir.resolve("node-versions"), "installation/bin");
        }
        if (nonBlank(env.get("NVM_DIR"))) {
            Path nvmDir = Path.of(env.get("NVM_DIR"));
            target.add(nvmDir.resolve("current").resolve("bin"));
            addNewestVersionDirs(target, nvmDir.resolve("versions").resolve("node"), "bin");
        }
        // 环境变量没配全时，还可以按用户主目录下的默认布局找。
        if (userHome == null) return;
        target.add(userHome.resolve(".volta").resolve("bin"));
        target.add(userHome.resolve(".local").resolve("share").resolve("mise").resolve("shims"));
        target.add(userHome.resolve(".mise").resolve("shims"));
        target.add(userHome.resolve(".fnm").resolve("current").resolve("bin"));
        target.add(userHome.resolve(".fnm").resolve("aliases").resolve("default").resolve("bin"));
        target.add(userHome.resolve(".local").resolve("share").resolve("fnm").resolve("aliases").resolve("default")
            .resolve("bin"));
        addNewestVersionDirs(target, userHome.resolve(".fnm").resolve("node-versions"), "installation/bin");
        addNewestVersionDirs(target,
            userHome.resolve(".local").resolve("share").resolve("fnm").resolve("node-versions"),
            "installation/bin");
        target.add(userHome.resolve(".nvm").resolve("current").resolve("bin"));
        addNewestVersionDirs(target, userHome.resolve(".nvm").resolve("versions").resolve("node"), "bin");
        target.add(userHome.resolve(".asdf").resolve("shims"));
    }

    /** 版本管理器可能同时装了多个 Node，把较新的版本排在前面。 */
    private static void addNewestVersionDirs(List<Path> target, Path versionsRoot, String relativeBin) {
        if (versionsRoot == null || !Files.isDirectory(versionsRoot)) return;
        List<Path> dirs;
        try (Stream<Path> entries = Files.list(versionsRoot)) {
            dirs = entries.filter(Files::isDirectory)
                .sorted((a, b) -> compareVersionNames(b.getFileName().toString(), a.getFileName().toString())).toList();
        } catch (IOException e) {
            log.debug("扫描 Node 版本管理器目录失败 {}: {}", versionsRoot, e.getMessage());
            return;
        }
        // 有的目录本身就放着命令，有的还要再往下找一层。
        for (Path dir : dirs) {
            Path candidate = relativeBin.isEmpty() ? dir : dir.resolve(relativeBin);
            if (Files.isDirectory(candidate)) target.add(candidate);
        }
    }

    /** 按数字逐段比，不能按文件名把 v9 排到 v20 前面。 */
    private static int compareVersionNames(String left, String right) {
        int[] a = parseSemver(left);
        int[] b = parseSemver(right);
        for (int i = 0; i < 3; i++) {
            if (a[i] != b[i]) {
                return Integer.compare(a[i], b[i]);
            }
        }
        return left.compareTo(right);
    }

    /** 有些目录名带 v 前缀，缺少或读不出的版本段按零比较。 */
    private static int[] parseSemver(String raw) {
        String cleaned = raw.startsWith("v") || raw.startsWith("V") ? raw.substring(1) : raw;
        String[] parts = SEMVER_SPLIT.split(cleaned);
        int[] nums = new int[3];
        for (int i = 0; i < Math.min(3, parts.length); i++) {
            try {
                nums[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException ignored) {
                nums[i] = 0;
            }
        }
        return nums;
    }

    private static void addIfNonBlank(List<Path> target, String root, String... rest) {
        if (nonBlank(root)) {
            target.add(Path.of(root, rest));
        }
    }

    /** 优先用和 Node 放在一起的 npm，找不到才查 PATH。 */
    private static Path sibling(Path node, String name) {
        return executable(Stream.concat(Stream.of(node.getParent()), ExecutablePath.directories(System.getenv("PATH"))),
            name, HostOs.isWindows());
    }

    /** Windows 还要找命令脚本，其他系统则要确认文件有执行权限。 */
    private static Path executable(Stream<Path> directories, String name, boolean windows) {
        String[] names = windows ? new String[] {name + ".exe", name + ".cmd"} : new String[] {name};
        return ExecutablePath.candidates(directories, names).filter(Files::isRegularFile)
            .filter(path -> windows || Files.isExecutable(path)).findFirst().orElse(null);
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }
}
