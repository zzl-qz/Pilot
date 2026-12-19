package com.pilot.core.exec;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.pilot.core.util.HostOs;

/**
 * 构建工具启动前对齐 JAVA_HOME。
 *
 * <p>保留用户已配置的有效 {@code JAVA_HOME}（例如项目需要的 JDK 8/11/17/21），绝不无条件覆盖为 Pilot 自身的 JDK 25；
 * 仅在以下两种场景才回退到 Pilot 完整 JDK：
 * <ol>
 *   <li>当前环境未配置 {@code JAVA_HOME} 或其指向的路径不是有效 JDK；</li>
 *   <li>当前构建直接写入 Pilot 自身运行期 classpath 目录且外部 JDK 版本更旧（避免编译失败掏空在跑服务的 class）。</li>
 * </ol>
 */
public final class BuildToolEnvironment {
    private static final Set<String> BUILD_TOOLS =
        Set.of("mvn", "mvn.cmd", "mvnw", "mvnw.cmd", "gradle", "gradle.bat", "gradlew", "gradlew.bat");
    private static final Set<String> MAVEN_TOOLS = Set.of("mvn", "mvn.cmd", "mvnw", "mvnw.cmd");
    private static final String INCREMENTAL_OFF = "-Dmaven.compiler.useIncrementalCompilation=false";
    private static final Pattern LEADING_VERSION = Pattern.compile("^\\d+");
    private static final String VERSION_KEY = "JAVA_VERSION=";

    private BuildToolEnvironment() {
    }

    public static void applyTo(Map<String, String> environment, List<String> command) {
        applyTo(environment, command, null, "", System.getProperty("java.home"));
    }

    public static void applyTo(Map<String, String> environment, List<String> command, Path workdir) {
        applyTo(environment, command, workdir, System.getProperty("java.class.path", ""),
            System.getProperty("java.home"));
    }

    static void applyTo(Map<String, String> environment, List<String> command, String pilotJavaHome) {
        applyTo(environment, command, null, "", pilotJavaHome);
    }

    static void applyTo(Map<String, String> environment, List<String> command, Path workdir, String classpath,
        String pilotJavaHome) {
        if (environment == null || command == null || command.isEmpty() || !isBuildTool(command)) {
            return;
        }
        if (!hasCompiler(pilotJavaHome)) {
            return;
        }
        int pilotFeature = feature(pilotJavaHome);
        if (pilotFeature <= 0) {
            return;
        }
        String javaHomeKey = findKey(environment, "JAVA_HOME");
        String existingJavaHome = environment.get(javaHomeKey);
        boolean existingValid = hasValidJavaHome(existingJavaHome);
        if (existingValid) {
            boolean selfBuild = workdir != null && writesIntoRunningClasspath(workdir, classpath);
            if (!selfBuild || feature(existingJavaHome) >= pilotFeature) {
                return;
            }
        }
        environment.put(javaHomeKey, pilotJavaHome);
        String bin = Path.of(pilotJavaHome, "bin").toString();
        String pathKey = findKey(environment, "PATH");
        String current = environment.getOrDefault(pathKey, "");
        environment.put(pathKey, current.isBlank() ? bin : bin + File.pathSeparator + current);
    }

    /**
     * 显式 {@code JAVA_HOME=...} 前缀覆盖时同步把 {@code <JAVA_HOME>/bin} 前置到 {@code PATH}，
     * 确保 Windows/macOS/Linux 下构建工具与子进程 {@code java}/{@code javac} 一致命中目标 JDK。
     */
    public static void applyExplicitJavaHome(Map<String, String> environment, String javaHome) {
        if (environment == null || javaHome == null || javaHome.isBlank()) {
            return;
        }
        String trimmed = javaHome.strip();
        environment.put(findKey(environment, "JAVA_HOME"), trimmed);
        try {
            Path bin = Path.of(trimmed, "bin");
            if (Files.isDirectory(bin)) {
                String pathKey = findKey(environment, "PATH");
                String current = environment.getOrDefault(pathKey, "");
                environment.put(pathKey, current.isBlank() ? bin.toString() : bin + File.pathSeparator + current);
            }
        } catch (InvalidPathException ignored) {
            // 非法路径时只写入 JAVA_HOME，让目标命令给出原始报错
        }
    }

    /**
     * 命中「构建产物就是 Pilot 自己正在加载的类目录」时关掉 Maven 增量编译。
     *
     * <p>maven-compiler-plugin 增量编译会先删掉模块上一批 class 再全量重编；构建一旦失败或被打断，模块输出就被掏空，
     * 仍在运行的服务随后 {@code NoClassDefFoundError}。关掉增量后失败只会留下旧 class，不会破坏在跑的服务。
     *
     * <p>参数走 {@code MAVEN_ARGS} 而不是拼命令行：命令常被 {@code cmd /c "..."} 或沙箱包成单个字符串，追加在
     * 引号外的参数 Maven 根本看不到。
     *
     * @param workdir 命令工作目录；只有它能覆盖到 Pilot 的 classpath 目录时才介入
     */
    public static void applyMavenIncrementalGuard(Map<String, String> environment, List<String> command, Path workdir) {
        applyMavenIncrementalGuard(environment, command, workdir, System.getProperty("java.class.path", ""));
    }

    static void applyMavenIncrementalGuard(Map<String, String> environment, List<String> command, Path workdir,
        String classpath) {
        if (environment == null || command == null || command.isEmpty() || workdir == null) {
            return;
        }
        if (!containsTool(command, MAVEN_TOOLS)) {
            return;
        }
        if (!writesIntoRunningClasspath(workdir, classpath)) {
            return;
        }
        String key = findKey(environment, "MAVEN_ARGS");
        String existing = environment.getOrDefault(key, "").strip();
        if (existing.contains(INCREMENTAL_OFF)) {
            return;
        }
        environment.put(key, existing.isEmpty() ? INCREMENTAL_OFF : INCREMENTAL_OFF + " " + existing);
    }

    private static boolean writesIntoRunningClasspath(Path workdir, String classpath) {
        Path root = workdir.toAbsolutePath().normalize();
        for (String entry : classpath.split(File.pathSeparator)) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            try {
                Path dir = Path.of(entry).toAbsolutePath().normalize();
                if (Files.isDirectory(dir) && dir.startsWith(root)) {
                    return true;
                }
            } catch (InvalidPathException ignored) {
                // 非文件系统路径（例如 URL）不参与判断
            }
        }
        return false;
    }

    public static boolean isBuildTool(List<String> command) {
        return containsTool(command, BUILD_TOOLS);
    }

    private static boolean containsTool(List<String> command, Set<String> tools) {
        for (String token : command) {
            if (token == null) {
                continue;
            }
            for (String part : token.split("[^A-Za-z0-9._-]+")) {
                String name = part.toLowerCase(Locale.ROOT);
                if (name.endsWith(".cmd") || name.endsWith(".bat")) {
                    name = name.substring(0, name.length() - 4);
                }
                if (tools.contains(name)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasValidJavaHome(String javaHome) {
        if (javaHome == null || javaHome.isBlank()) {
            return false;
        }
        boolean windows = HostOs.isWindows();
        try {
            Path bin = Path.of(javaHome.strip(), "bin");
            return Files.isRegularFile(bin.resolve(windows ? "java.exe" : "java"));
        } catch (InvalidPathException e) {
            return false;
        }
    }

    private static boolean hasCompiler(String javaHome) {
        if (javaHome == null || javaHome.isBlank()) {
            return false;
        }
        boolean windows = HostOs.isWindows();
        try {
            Path bin = Path.of(javaHome.strip(), "bin");
            return Files.isRegularFile(bin.resolve(windows ? "java.exe" : "java"))
                && Files.isRegularFile(bin.resolve(windows ? "javac.exe" : "javac"));
        } catch (InvalidPathException e) {
            return false;
        }
    }

    /** 从 JDK 的 release 文件读 feature 版本；不是 JDK 或读不到时返回 0。 */
    private static int feature(String javaHome) {
        if (javaHome == null || javaHome.isBlank()) {
            return 0;
        }
        try {
            Path release = Path.of(javaHome.strip(), "release");
            if (!Files.isRegularFile(release)) {
                return 0;
            }
            for (String line : Files.readAllLines(release, StandardCharsets.UTF_8)) {
                String text = line.strip();
                if (!text.startsWith(VERSION_KEY)) {
                    continue;
                }
                return parseFeature(text.substring(VERSION_KEY.length()).replace("\"", "").strip());
            }
            return 0;
        } catch (IOException | InvalidPathException e) {
            return 0;
        }
    }

    /** {@code 1.8.0_412} 与 {@code 25.0.5} 都按 feature 版本比较。 */
    private static int parseFeature(String version) {
        String normalized = version.startsWith("1.") ? version.substring(2) : version;
        Matcher matcher = LEADING_VERSION.matcher(normalized);
        return matcher.find() ? Integer.parseInt(matcher.group()) : 0;
    }

    private static String findKey(Map<String, String> environment, String fallback) {
        for (String key : environment.keySet()) {
            if (fallback.equalsIgnoreCase(key)) {
                return key;
            }
        }
        return fallback;
    }
}
