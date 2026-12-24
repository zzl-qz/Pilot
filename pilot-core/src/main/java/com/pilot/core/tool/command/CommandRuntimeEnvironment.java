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
import java.util.stream.Stream;

import com.pilot.core.exec.EnvironmentSanitizer;
import com.pilot.core.exec.ProjectToolchainResolver;
import com.pilot.core.runtime.ExecutablePath;
import com.pilot.core.runtime.bootstrap.RuntimeEnvironment;
import com.pilot.core.util.HostOs;

import lombok.extern.slf4j.Slf4j;

/**
 * 命令子进程运行环境准备工具：负责清理敏感环境变量、补齐跨平台开发 PATH、匹配项目工具链（JDK/venv/node_modules/.bin）
 * 与解析本机可执行文件及构建 wrapper
 */
@Slf4j
final class CommandRuntimeEnvironment {

    private static final int WRAPPER_INSPECT_BYTES = 16_384; // 检查 wrapper 脚本前缀时读取的字节上限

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

    /**
     * 按跨平台规则清洗并组装子进程环境变量，优先保留工作区声明的工具链并规避沙箱内凭据/缓存冲突
     */
    static void prepareEnvironment(Map<String, String> environment, Path workspace, Path workdir, String pilotJavaHome,
        boolean windows, boolean managedServiceMode, boolean augmentDeveloperPath) {
        // 1. 过滤非白名单环境变量，隔离宿主凭据与无关上下文
        EnvironmentSanitizer sanitizer = EnvironmentSanitizer.defaults();
        environment.keySet().removeIf(key -> !sanitizer.allowed(key));

        String pathKey = ExecutablePath.key(environment);
        augmentDeveloperPathIfEnabled(environment, pathKey, windows, augmentDeveloperPath);

        // 2. 匹配项目声明的 JDK；已有有效 JAVA_HOME 必须保留，避免被 Pilot 自带 JDK 或最小 JRE 覆盖
        String javaHomeKey = findKey(environment, "JAVA_HOME");
        String existingJavaHome = environment.get(javaHomeKey);
        boolean matchedProjectJdk =
            applyWorkspaceJdk(environment, workspace, javaHomeKey, pathKey, existingJavaHome, windows);
        if (!matchedProjectJdk && !isValidJavaHome(existingJavaHome, false, windows)
            && isValidJavaHome(pilotJavaHome, true, windows)) {
            String bin = Path.of(pilotJavaHome, "bin").toString();
            environment.put(javaHomeKey, pilotJavaHome);
            prependPath(environment, pathKey, bin);
        }

        // 3. 注入随包分发的工具目录、工作区本地 node/venv 及 Node/pnpm 沙箱护栏
        String bundledBin = RuntimeEnvironment.bundledBinPath().strip();
        if (!bundledBin.isBlank()) {
            prependPath(environment, pathKey, bundledBin);
        }
        applyWorkspaceLocalBins(environment, workspace, workdir, pathKey, windows);
        applyNodePnpmSandboxGuard(environment, workspace, workdir, windows);

        // 4. 补齐非交互与 UTF-8 输出默认值；受管开发服务不强制保留 CI 标志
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

    /**
     * 将 npm/pnpm userconfig 指向空设备（/dev/null 或 NUL），防止沙箱内读取宿主 ~/.npmrc 触发 EPERM 误报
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

    /**
     * 结合工作区本地工具链与给定 PATH 解析目标可执行文件；非法文件名按未找到处理，交给后续命令校验给出清晰错误
     */
    static Path resolveOnPath(String name, String path, Path workspace, Path workdir, boolean windows) {
        try {
            Map<String, String> environment = new HashMap<>();
            boolean hasPath = path != null && !path.isBlank();
            environment.put("PATH", hasPath ? path : "");
            boolean hostWindows = HostOs.isWindows();
            prepareEnvironment(environment, workspace, workdir, System.getProperty("java.home"), windows, false,
                hasPath && windows == hostWindows);

            Stream<Path> directories = ExecutablePath.directories(ExecutablePath.inherited(environment), String::trim);
            return ExecutablePath.executableCandidates(directories, name, windows).filter(Files::isRegularFile)
                .findFirst().orElse(null);
        } catch (RuntimeException invalidName) {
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
     * 检查 JAR 模式的 mvnw/gradlew 是否缺失配套 wrapper jar（纯脚本模式不受影响）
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
        if (matchesExistingJdkMajor(existingJavaHome, target, windows)) return true;
        Optional<Path> matched = ProjectToolchainResolver.findInstalledJdk(target);
        if (matched.isEmpty()) {
            return false;
        }
        Path jdkHome = matched.get();
        environment.put(javaHomeKey, jdkHome.toString());
        prependPath(environment, pathKey, jdkHome.resolve("bin").toString());
        return true;
    }

    private static void augmentDeveloperPathIfEnabled(Map<String, String> environment, String pathKey,
        boolean windows, boolean augmentDeveloperPath) {
        if (!augmentDeveloperPath) return;
        String homeDir = resolveHomeDirectory(environment, windows);
        String augmentedPath = ExecutablePath.augmentDeveloperPath(environment.get(pathKey), homeDir, windows);
        if (!augmentedPath.isBlank()) environment.put(pathKey, augmentedPath);
    }

    private static boolean matchesExistingJdkMajor(String existingJavaHome, int target, boolean windows) {
        if (!isValidJavaHome(existingJavaHome, true, windows)) return false;
        try {
            return ProjectToolchainResolver.readJdkMajor(Path.of(existingJavaHome.strip())) == target;
        } catch (InvalidPathException e) {
            log.debug("现有 JAVA_HOME 路径无效，改为按项目声明版本 {} 自动查找 JDK: {}", target, e.getMessage());
            return false;
        }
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
        if (venv.isEmpty()) return;
        Path venvRoot = venv.get();
        String binDir = windows ? "Scripts" : "bin";
        prependPath(environment, pathKey, venvRoot.resolve(binDir).toString());
        environment.putIfAbsent("VIRTUAL_ENV", venvRoot.toString());
    }

    private static void applyNodePnpmSandboxGuard(Map<String, String> environment, Path workspace, Path workdir,
        boolean windows) {
        if (!isNodePnpmWorkspace(workspace, workdir)) {
            return;
        }
        // pnpm v8/v9 读取 npm_config_*，v10/v11 改为读取 pnpm_config_*，双写以兼容全版本
        if (!containsKeyIgnoreCase(environment, "npm_config_verify_deps_before_run")) {
            environment.put("npm_config_verify_deps_before_run", "false");
        }
        if (!containsKeyIgnoreCase(environment, "pnpm_config_verify_deps_before_run")) {
            environment.put("pnpm_config_verify_deps_before_run", "false");
        }
        applySandboxedNpmUserConfigGuard(environment, windows);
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
