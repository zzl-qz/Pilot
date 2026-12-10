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
 * 浏览器 sidecar 脚本释放、{@code playwright-core}/Chromium 依赖安装以及跨平台节点与桌面会话探测。
 *
 * <p>sidecar 依赖模块列表统一复用 {@link PlaywrightBackend#SIDECAR_SUPPORT_FILES}，杜绝多处清单漂移。
 */
@Slf4j
final class BrowserProvisioner {
    static final String PLAYWRIGHT_VERSION = "1.64.1";
    static final String SCRIPT_NAME = "browser-sidecar.mjs";
    private static final String SCRIPT_RESOURCE = "browser/browser-sidecar.mjs";
    private static final Duration NPM_INSTALL_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration CHROMIUM_INSTALL_TIMEOUT = Duration.ofMinutes(15);

    @FunctionalInterface
    interface CommandRunner {
        int run(Path home, Path node, Duration timeout, List<String> command, Map<String, String> environment);
    }

    private BrowserProvisioner() {
    }

    static boolean installPlaywright(Path home, Path node, RuntimeMirrors mirrors, CommandRunner runner) {
        Path npm = sibling(node, "npm");
        if (npm == null) {
            log.warn("没有找到 npm，无法安装 playwright-core");
            return false;
        }
        log.info("第一次使用浏览器验证，正在安装 playwright-core@{}", PLAYWRIGHT_VERSION);
        List<String> command = NpmInstall.command(npm, List.of("--omit=dev"));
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

    static boolean installChromium(Path home, Path node, Path browsers, RuntimeMirrors mirrors, CommandRunner runner) {
        Path cli = home.resolve("node_modules").resolve("playwright-core").resolve("cli.js");
        if (!Files.isRegularFile(cli)) {
            return false;
        }
        log.info("本机没有可用的浏览器，正在下载内置 Chromium（完整版约 400MB，仅此一次，落盘 {}）", browsers);
        List<String> command = List.of(node.toString(), cli.toString(), "install", "chromium", "--no-shell");
        Map<String, String> base = new LinkedHashMap<>();
        base.put("PLAYWRIGHT_BROWSERS_PATH", browsers.toString());
        if (runner.run(home, node, CHROMIUM_INSTALL_TIMEOUT, command, base) == 0 && hasChromium(browsers)) {
            return true;
        }
        log.info("首次下载未成功，使用备用 Chromium 镜像重试");
        Map<String, String> mirror = new LinkedHashMap<>(base);
        mirror.putAll(mirrors.chromiumEnvironment());
        return runner.run(home, node, CHROMIUM_INSTALL_TIMEOUT, command, mirror) == 0 && hasChromium(browsers);
    }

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

    static Path sharedRepositoryRuntime(BrowserHome browserHome, Path home, Path workingDirectory) {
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
        return Files.isDirectory(candidate.resolve("node_modules").resolve("playwright-core")) ? candidate : null;
    }

    static Path browsersPath(Path home, String browsersDir) {
        if (browsersDir == null || browsersDir.isEmpty()) {
            return home.resolve("browsers");
        }
        Path configured = Path.of(browsersDir);
        return configured.isAbsolute() ? configured.normalize()
            : SourceLayout.workingDirectory().resolve(configured).normalize();
    }

    static int runCommand(Path home, Path node, Duration timeout, List<String> command,
        Map<String, String> environment) {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(home.toFile());
        String path = builder.environment().getOrDefault("PATH", "");
        builder.environment().put("PATH", node.getParent() + File.pathSeparator + path);
        RuntimeMirrors.applyEnvironment(builder.environment(), environment);
        return ProcessSupport.runLogged(builder, home.resolve("install.log"), timeout, log);
    }

    static void writeSidecarScripts(Path script) throws IOException {
        for (String name : PlaywrightBackend.SIDECAR_SUPPORT_FILES) {
            Path target = script.resolveSibling(name);
            try (InputStream input = new ClassPathResource("browser/" + name).getInputStream()) {
                byte[] bytes = input.readAllBytes();
                if (!Files.isRegularFile(target) || !Arrays.equals(Files.readAllBytes(target), bytes)) {
                    Files.write(target, bytes);
                }
            }
        }
        byte[] bundled;
        try (InputStream in = new ClassPathResource(SCRIPT_RESOURCE).getInputStream()) {
            bundled = in.readAllBytes();
        }
        if (Files.isRegularFile(script) && Arrays.equals(Files.readAllBytes(script), bundled)) {
            return;
        }
        Files.copy(new ByteArrayInputStream(bundled), script, StandardCopyOption.REPLACE_EXISTING);
    }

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
        Path file = home.resolve("package.json");
        if (Files.isRegularFile(file) && Files.readString(file).equals(json)) {
            return;
        }
        Files.writeString(file, json, StandardCharsets.UTF_8);
    }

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

    static Path findNode() {
        var bundled = ExecutablePath.directories(RuntimeEnvironment.bundledBinPath());
        var inherited = ExecutablePath.directories(System.getenv("PATH"));
        List<Path> platformFallback = new ArrayList<>();
        if (HostOs.isWindows()) {
            addIfNonBlank(platformFallback, System.getenv("ProgramFiles"), "nodejs");
            addIfNonBlank(platformFallback, System.getenv("ProgramFiles(x86)"), "nodejs");
            addIfNonBlank(platformFallback, System.getenv("LOCALAPPDATA"), "Programs", "nodejs");
        } else {
            platformFallback.add(Path.of("/opt/homebrew/bin"));
            platformFallback.add(Path.of("/usr/local/bin"));
            platformFallback.add(Path.of("/usr/bin"));
        }
        return executable(Stream.concat(Stream.concat(bundled, inherited), platformFallback.stream()), "node");
    }

    private static void addIfNonBlank(List<Path> target, String root, String... rest) {
        if (nonBlank(root)) {
            target.add(Path.of(root, rest));
        }
    }

    private static Path sibling(Path node, String name) {
        return executable(Stream.concat(Stream.of(node.getParent()), ExecutablePath.directories(System.getenv("PATH"))),
            name);
    }

    private static Path executable(Stream<Path> directories, String name) {
        boolean windows = HostOs.isWindows();
        String[] names = windows ? new String[] {name + ".exe", name + ".cmd"} : new String[] {name};
        return ExecutablePath.candidates(directories, names).filter(Files::isRegularFile).filter(Files::isExecutable)
            .findFirst().orElse(null);
    }

    private static boolean nonBlank(String value) {
        return value != null && !value.isBlank();
    }
}
