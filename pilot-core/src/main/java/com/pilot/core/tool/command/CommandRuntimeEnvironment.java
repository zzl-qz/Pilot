package com.pilot.core.tool.command;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.ProjectToolchainResolver;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.runtime.bootstrap.RuntimeEnvironment;
import com.pilot.core.util.HostOs;

/** Prepares the environment and executable paths used to launch commands. */
final class CommandRuntimeEnvironment {
    private static final Logger LOG = LoggerFactory.getLogger(CommandRuntimeEnvironment.class);
    private static final int WRAPPER_INSPECT_BYTES = 16_384;

    private CommandRuntimeEnvironment() {
    }

    static void prepareEnvironment(Map<String, String> environment) {
        prepareEnvironment(environment, false);
    }

    static void prepareEnvironment(Map<String, String> environment, boolean managedServiceMode) {
        prepareEnvironment(environment, null, null, System.getProperty("java.home"), HostOs.isWindows(),
            managedServiceMode, true);
    }

    static void prepareEnvironment(Map<String, String> environment, Path workspace, Path workdir,
        boolean managedServiceMode) {
        prepareEnvironment(environment, workspace, workdir, System.getProperty("java.home"), HostOs.isWindows(),
            managedServiceMode, true);
    }

    static void prepareEnvironment(Map<String, String> environment, String pilotJavaHome, boolean windows) {
        prepareEnvironment(environment, null, null, pilotJavaHome, windows, false, true);
    }

    static void prepareEnvironment(Map<String, String> environment, String pilotJavaHome, boolean windows,
        boolean managedServiceMode) {
        prepareEnvironment(environment, null, null, pilotJavaHome, windows, managedServiceMode, true);
    }

    static void prepareEnvironment(Map<String, String> environment, Path workspace, Path workdir, String pilotJavaHome,
        boolean windows, boolean managedServiceMode, boolean augmentDeveloperPath) {
        EnvironmentSanitizer sanitizer = EnvironmentSanitizer.defaults();
        environment.keySet().removeIf(key -> !sanitizer.allowed(key));

        String pathKey = ExecutablePath.key(environment);
        if (augmentDeveloperPath) {
            String homeDir = resolveHomeDirectory(environment, windows);
            String augmentedPath = ExecutablePath.augmentDeveloperPath(environment.get(pathKey), homeDir, windows);
            if (!augmentedPath.isBlank()) {
                environment.put(pathKey, augmentedPath);
            }
        }

        String javaHomeKey = findKey(environment, "JAVA_HOME");
        String existingJavaHome = environment.get(javaHomeKey);
        boolean matchedProjectJdk =
            applyWorkspaceJdk(environment, workspace, javaHomeKey, pathKey, existingJavaHome, windows);
        // 已有有效 JAVA_HOME（如用户项目配置的 JDK 8/11/17）必须保留，避免被 Pilot 自身的 JDK 25 或 jlink 最小 JRE 劫持。
        if (!matchedProjectJdk && !isValidJavaHome(existingJavaHome, false, windows)
            && isValidJavaHome(pilotJavaHome, true, windows)) {
            String bin = Path.of(pilotJavaHome, "bin").toString();
            environment.put(javaHomeKey, pilotJavaHome);
            prependPath(environment, pathKey, bin);
        }

        String bundledBin = RuntimeEnvironment.bundledBinPath().strip();
        if (!bundledBin.isBlank()) {
            prependPath(environment, pathKey, bundledBin);
        }

        applyWorkspaceLocalBins(environment, workspace, workdir, pathKey, windows);
        applyNodePnpmSandboxGuard(environment, workspace, workdir, windows);

        if (managedServiceMode) {
            removeIgnoreCase(environment, "CI");
        }
        environment.put("PAGER", "cat");
        environment.put("GIT_PAGER", "cat");
        environment.put("GIT_TERMINAL_PROMPT", "0");
        environment.putIfAbsent("PYTHONUTF8", "1");
        environment.putIfAbsent("PYTHONIOENCODING", "utf-8");
        if (!windows && !environment.containsKey("LANG") && !environment.containsKey("LC_ALL")) {
            environment.put("LANG", "en_US.UTF-8");
        }
    }

    private static boolean applyWorkspaceJdk(Map<String, String> environment, Path workspace, String javaHomeKey,
        String pathKey, String existingJavaHome, boolean windows) {
        if (workspace == null) {
            return false;
        }
        OptionalInt requiredMajor = ProjectToolchainResolver.detectRequiredJavaMajor(workspace);
        if (requiredMajor.isEmpty()) {
            return false;
        }
        int target = requiredMajor.getAsInt();
        if (isValidJavaHome(existingJavaHome, true, windows)) {
            try {
                if (ProjectToolchainResolver.readJdkMajor(Path.of(existingJavaHome.strip())) == target) {
                    return true;
                }
            } catch (InvalidPathException e) {
                LOG.debug("现有 JAVA_HOME 路径无效，改为按项目声明版本 {} 自动查找 JDK: {}", target, e.getMessage());
            }
        }
        Optional<Path> matched = ProjectToolchainResolver.findInstalledJdk(target);
        if (matched.isEmpty()) {
            return false;
        }
        Path jdkHome = matched.get();
        environment.put(javaHomeKey, jdkHome.toString());
        prependPath(environment, pathKey, jdkHome.resolve("bin").toString());
        return true;
    }

    private static void applyWorkspaceLocalBins(Map<String, String> environment, Path workspace, Path workdir,
        String pathKey, boolean windows) {
        if (workspace == null) {
            return;
        }
        List<Path> nodeBins = ProjectToolchainResolver.detectLocalNodeBins(workspace, workdir);
        for (int i = nodeBins.size() - 1; i >= 0; i--) {
            prependPath(environment, pathKey, nodeBins.get(i).toString());
        }
        Optional<Path> venv = ProjectToolchainResolver.detectLocalPythonVenv(workspace, windows);
        if (venv.isPresent()) {
            Path venvRoot = venv.get();
            String binDir = windows ? "Scripts" : "bin";
            prependPath(environment, pathKey, venvRoot.resolve(binDir).toString());
            environment.putIfAbsent("VIRTUAL_ENV", venvRoot.toString());
        }
    }

    private static void applyNodePnpmSandboxGuard(Map<String, String> environment, Path workspace, Path workdir,
        boolean windows) {
        if (!isNodePnpmWorkspace(workspace, workdir)) {
            return;
        }
        // pnpm v8/v9 读取 npm_config_*，pnpm v10/v11 改为读取 pnpm_config_*，双写以全版本护住本地 node_modules。
        if (!containsKeyIgnoreCase(environment, "npm_config_verify_deps_before_run")) {
            environment.put("npm_config_verify_deps_before_run", "false");
        }
        if (!containsKeyIgnoreCase(environment, "pnpm_config_verify_deps_before_run")) {
            environment.put("pnpm_config_verify_deps_before_run", "false");
        }
        applySandboxedNpmUserConfigGuard(environment, windows);
    }

    /**
     * OS 沙箱禁止读取宿主 {@code ~/.npmrc} 以保护私仓令牌；将 {@code userconfig} 指向空设备（{@code /dev/null} / {@code NUL}）
     * 可避免 {@code npm}/{@code npx}/{@code pnpm} 在启动时因读取 {@code ~/.npmrc} 触发 {@code EPERM} 与 {@code host-cache} 误报，
     * 同时不放开任何宿主凭据文件。
     */
    static void applySandboxedNpmUserConfigGuard(Map<String, String> environment, boolean windows) {
        String nullConfig = windows ? "NUL" : "/dev/null";
        if (!containsKeyIgnoreCase(environment, "npm_config_userconfig")) {
            environment.put("npm_config_userconfig", nullConfig);
        }
        if (!containsKeyIgnoreCase(environment, "pnpm_config_userconfig")) {
            environment.put("pnpm_config_userconfig", nullConfig);
        }
    }

    private static boolean isNodePnpmWorkspace(Path workspace, Path workdir) {
        for (Path dir : List.of(workspace == null ? Path.of("") : workspace, workdir == null ? Path.of("") : workdir)) {
            if (dir.toString().isEmpty() || !Files.isDirectory(dir)) {
                continue;
            }
            if (Files.isRegularFile(dir.resolve("pnpm-lock.yaml"))
                || Files.isRegularFile(dir.resolve("pnpm-workspace.yaml"))
                || (Files.isRegularFile(dir.resolve("package.json"))
                    && Files.isDirectory(dir.resolve("node_modules")))) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsKeyIgnoreCase(Map<String, String> environment, String targetKey) {
        for (String key : environment.keySet()) {
            if (targetKey.equalsIgnoreCase(key)) {
                return true;
            }
        }
        return false;
    }

    private static String resolveHomeDirectory(Map<String, String> environment, boolean windows) {
        String key = findKey(environment, windows ? "USERPROFILE" : "HOME");
        String value = environment.get(key);
        if (value != null && !value.isBlank()) {
            return value.strip();
        }
        return System.getProperty("user.home", "");
    }

    private static void removeIgnoreCase(Map<String, String> environment, String targetKey) {
        environment.keySet().removeIf(key -> targetKey.equalsIgnoreCase(key));
    }

    private static void prependPath(Map<String, String> environment, String pathKey, String bin) {
        String current = environment.getOrDefault(pathKey, "");
        String prefix = bin + File.pathSeparator;
        current = current.startsWith(prefix) ? current.substring(prefix.length()) : current.equals(bin) ? "" : current;
        environment.put(pathKey, current.isBlank() ? bin : bin + File.pathSeparator + current);
    }

    private static String findKey(Map<String, String> environment, String fallback) {
        for (String key : environment.keySet()) {
            if (fallback.equalsIgnoreCase(key)) {
                return key;
            }
        }
        return fallback;
    }

    static boolean isValidJavaHome(String dir, boolean requireCompiler, boolean windows) {
        if (dir == null || dir.isBlank()) {
            return false;
        }
        try {
            Path bin = Path.of(dir.strip(), "bin");
            String javaBin = windows ? "java.exe" : "java";
            if (!Files.isRegularFile(bin.resolve(javaBin))) {
                return false;
            }
            if (!requireCompiler) {
                return true;
            }
            String javacBin = windows ? "javac.exe" : "javac";
            return Files.isRegularFile(bin.resolve(javacBin));
        } catch (InvalidPathException e) {
            return false;
        }
    }

    static Path resolveOnPath(String name, String path, boolean windows) {
        return resolveOnPath(name, path, null, null, windows);
    }

    static Path resolveOnPath(String name, String path, Path workspace, Path workdir, boolean windows) {
        try {
            Map<String, String> environment = new HashMap<>();
            boolean hasPath = path != null && !path.isBlank();
            environment.put("PATH", hasPath ? path : "");
            boolean hostWindows = HostOs.isWindows();
            prepareEnvironment(environment, workspace, workdir, System.getProperty("java.home"), windows, false,
                hasPath && windows == hostWindows);

            var directories = ExecutablePath.directories(ExecutablePath.inherited(environment), String::trim);
            return ExecutablePath.executableCandidates(directories, name, windows).filter(Files::isRegularFile)
                .findFirst().orElse(null);
        } catch (RuntimeException invalidName) {
            // 命令段可能不是文件名（如 $env:TEMP=... 或含冒号的表达式），按"PATH 上没有"处理，
            // 交给后续 shell/命令校验给出可读错误，而不是抛 InvalidPathException 终止整个运行。
            return null;
        }
    }

    static Path findWrapper(Path workspace, String baseName, boolean windows) {
        List<String> names = windows ? List.of(baseName + ".cmd", baseName + ".bat") : List.of(baseName);
        for (String name : names) {
            Path candidate = workspace.resolve(name);
            if (Files.isRegularFile(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 检查 JAR 模式的 mvnw/gradlew 是否缺失配套 wrapper jar（例如仓库 .gitignore 忽略了 maven-wrapper.jar）。
     * 自定义脚本或 Maven Wrapper 3.2+ only-script 不引用 wrapper jar，不受此判断影响。
     */
    static boolean isWrapperMissingJar(Path workspace, Path wrapper, String baseName) {
        if (workspace == null || wrapper == null || !Files.isRegularFile(wrapper)) {
            return false;
        }
        String text = readPrefix(wrapper);
        if ("mvnw".equals(baseName) && (text.contains("maven-wrapper.jar") || text.contains("MavenWrapperMain"))) {
            return !Files.isRegularFile(workspace.resolve(".mvn").resolve("wrapper").resolve("maven-wrapper.jar"));
        }
        if ("gradlew".equals(baseName) && (text.contains("gradle-wrapper.jar") || text.contains("GradleWrapperMain"))) {
            return !Files.isRegularFile(workspace.resolve("gradle").resolve("wrapper").resolve("gradle-wrapper.jar"));
        }
        return false;
    }

    private static String readPrefix(Path file) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            int len = Math.min(bytes.length, WRAPPER_INSPECT_BYTES);
            return new String(bytes, 0, len, StandardCharsets.ISO_8859_1);
        } catch (IOException e) {
            return "";
        }
    }
}
