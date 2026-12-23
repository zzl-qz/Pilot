package com.pilot.core.exec;

import com.pilot.core.util.HostOs;
import lombok.EqualsAndHashCode;
import lombok.Getter;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 构建工具启动前对齐 JAVA_HOME 与 Maven 增量编译保护。
 * 保留用户已配置的有效 JAVA_HOME，仅在未配置、指向无效 JDK 或自构建写入 Pilot 运行期 classpath 时自动切换。
 */
public final class BuildToolEnvironment {

    private static final Set<String> BUILD_TOOLS = Set.of("mvn", "mvn.cmd", "mvnw", "mvnw.cmd", "gradle", "gradle.bat",
            "gradlew", "gradlew.bat");
    private static final Set<String> MAVEN_TOOLS = Set.of("mvn", "mvn.cmd", "mvnw", "mvnw.cmd");
    private static final String INCREMENTAL_OFF = "-Dmaven.compiler.useIncrementalCompilation=false";
    private static final Pattern LEADING_VERSION = Pattern.compile("^\\d+");
    private static final String VERSION_KEY = "JAVA_VERSION=";
    private static final int MAX_JDK_DETECT_DEPTH = 8;

    private BuildToolEnvironment() {
    }

    /**
     * 项目 JDK 对齐结果，便于调用方感知目标版本是否已对齐或本机缺失
     */
    @Getter
    @EqualsAndHashCode
    public static class JdkAlignment {
        private final int requiredMajor; // 项目声明的目标 Java 主版本（未声明时为 0）
        private final int effectiveMajor; // 当前环境实际生效的 Java 主版本
        private final boolean aligned; // 是否已成功对齐目标 JDK
        private final Path resolvedHome; // 命中的 JDK 根目录（未对齐时为 null）

        public JdkAlignment(int requiredMajor, int effectiveMajor, boolean aligned, Path resolvedHome) {
            this.requiredMajor = requiredMajor;
            this.effectiveMajor = effectiveMajor;
            this.aligned = aligned;
            this.resolvedHome = resolvedHome;
        }

        public int requiredMajor() {
            return requiredMajor;
        }

        public int effectiveMajor() {
            return effectiveMajor;
        }

        public boolean aligned() {
            return aligned;
        }

        public Path resolvedHome() {
            return resolvedHome;
        }

        public boolean mismatched() {
            return requiredMajor > 0 && effectiveMajor > 0 && requiredMajor != effectiveMajor;
        }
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
        applyTo(environment, command, workdir, classpath, pilotJavaHome, ProjectToolchainResolver::findInstalledJdk);
    }

    static void applyTo(Map<String, String> environment, List<String> command, Path workdir, String classpath,
            String pilotJavaHome, IntFunction<Optional<Path>> jdkFinder) {
        if (environment == null || command == null || command.isEmpty() || !isBuildTool(command)) {
            return;
        }
        boolean selfBuild = workdir != null && writesIntoRunningClasspath(workdir, classpath);
        if (workdir != null && !selfBuild) {
            JdkAlignment alignment = alignProjectJdk(environment, workdir, jdkFinder);
            if (alignment.aligned()) {
                return;
            }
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
        if (existingValid && (!selfBuild || feature(existingJavaHome) >= pilotFeature)) {
            return;
        }
        applyJavaHomeToEnv(environment, pilotJavaHome);
    }

    /**
     * 按项目声明的目标 Java 主版本自动对齐子进程 JAVA_HOME 与 PATH（供本地诊断与 LSP 共用）
     */
    public static JdkAlignment alignProjectJdk(Map<String, String> environment, Path projectDir) {
        return alignProjectJdk(environment, projectDir, ProjectToolchainResolver::findInstalledJdk);
    }

    static JdkAlignment alignProjectJdk(Map<String, String> environment, Path projectDir,
            IntFunction<Optional<Path>> jdkFinder) {
        if (environment == null || projectDir == null) {
            return new JdkAlignment(0, effectiveJavaMajor(environment), false, null);
        }
        OptionalInt required = detectProjectJavaMajor(projectDir);
        if (required.isEmpty()) {
            return new JdkAlignment(0, effectiveJavaMajor(environment), false, null);
        }
        int target = required.getAsInt();
        String javaHomeKey = findKey(environment, "JAVA_HOME");
        String existingJavaHome = environment.get(javaHomeKey);
        if (hasCompiler(existingJavaHome) && feature(existingJavaHome) == target) {
            Path existingPath = Path.of(existingJavaHome.strip()).toAbsolutePath().normalize();
            prependJavaBin(environment, existingPath.resolve("bin"));
            return new JdkAlignment(target, target, true, existingPath);
        }
        Optional<Path> matched = jdkFinder == null ? Optional.empty() : jdkFinder.apply(target);
        if (matched.isPresent() && hasCompiler(matched.get().toString())) {
            Path home = matched.get().toAbsolutePath().normalize();
            applyJavaHomeToEnv(environment, home.toString());
            return new JdkAlignment(target, target, true, home);
        }
        return new JdkAlignment(target, effectiveJavaMajor(environment), false, null);
    }

    /**
     * 读取当前环境将使用的 JDK 主版本号（优先 JAVA_HOME，缺失时回退当前 JVM）
     */
    public static int effectiveJavaMajor(Map<String, String> environment) {
        if (environment != null) {
            String existing = environment.get(findKey(environment, "JAVA_HOME"));
            int detected = feature(existing);
            if (detected > 0) {
                return detected;
            }
        }
        return Runtime.version().feature();
    }

    /**
     * 沿项目目录向上探测最近的 Java 版本声明（支持多模块子目录继承父 pom.xml / build.gradle）
     */
    public static OptionalInt detectProjectJavaMajor(Path projectDir) {
        if (projectDir == null) {
            return OptionalInt.empty();
        }
        Path cursor = Files.isDirectory(projectDir)
                ? projectDir.toAbsolutePath().normalize()
                : projectDir.toAbsolutePath().normalize().getParent();
        for (int depth = 0; cursor != null && depth < MAX_JDK_DETECT_DEPTH; depth++) {
            OptionalInt detected = ProjectToolchainResolver.detectRequiredJavaMajor(cursor);
            if (detected.isPresent()) {
                return detected;
            }
            cursor = cursor.getParent();
        }
        return OptionalInt.empty();
    }

    /**
     * 显式 JAVA_HOME 前缀覆盖时同步把 bin 目录前置到 PATH，确保三平台工具链与 java/javac 版本一致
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
            // 非法路径时只写入 JAVA_HOME，交由目标命令给出原始错误
        }
    }

    /**
     * 当 Maven 构建产物覆盖 Pilot 正在加载的 classpath 目录时，通过 MAVEN_ARGS 关闭增量编译，
     * 避免构建失败先清空旧 class 导致运行中的服务触发 NoClassDefFoundError。
     */
    public static void applyMavenIncrementalGuard(Map<String, String> environment, List<String> command, Path workdir) {
        applyMavenIncrementalGuard(environment, command, workdir, System.getProperty("java.class.path", ""));
    }

    static void applyMavenIncrementalGuard(Map<String, String> environment, List<String> command, Path workdir,
            String classpath) {
        if (environment == null || command == null || command.isEmpty() || workdir == null) {
            return;
        }
        if (!containsTool(command, MAVEN_TOOLS) || !writesIntoRunningClasspath(workdir, classpath)) {
            return;
        }
        String key = findKey(environment, "MAVEN_ARGS");
        String existing = environment.getOrDefault(key, "").strip();
        if (existing.contains(INCREMENTAL_OFF)) {
            return;
        }
        environment.put(key, existing.isEmpty() ? INCREMENTAL_OFF : INCREMENTAL_OFF + " " + existing);
    }

    public static boolean isBuildTool(List<String> command) {
        return containsTool(command, BUILD_TOOLS);
    }

    /**
     * 探测 Java 项目是否依赖 Lombok，并从 ~/.m2 或 ~/.gradle 缓存定位 lombok-*.jar 供 jdtls 注入 -javaagent
     */
    public static Path findLombokJar(Path projectRoot) {
        return LombokJarLocator.findLombokJar(projectRoot);
    }

    public static Path findLombokJar(Path projectRoot, Path m2Repo, Path gradleCache) {
        return LombokJarLocator.findLombokJar(projectRoot, m2Repo, gradleCache);
    }

    private static void applyJavaHomeToEnv(Map<String, String> environment, String javaHome) {
        String javaHomeKey = findKey(environment, "JAVA_HOME");
        environment.put(javaHomeKey, javaHome);
        prependJavaBin(environment, Path.of(javaHome, "bin"));
    }

    private static void prependJavaBin(Map<String, String> environment, Path binDir) {
        String bin = binDir.toString();
        String pathKey = findKey(environment, "PATH");
        String current = environment.getOrDefault(pathKey, "");
        String prefix = bin + File.pathSeparator;
        if (current.equals(bin) || current.startsWith(prefix)) {
            return;
        }
        environment.put(pathKey, current.isBlank() ? bin : prefix + current);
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
                // 非文件系统路径不参与判断
            }
        }
        return false;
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
