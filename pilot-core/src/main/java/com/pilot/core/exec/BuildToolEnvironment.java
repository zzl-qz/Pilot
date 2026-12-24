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
            "gradlew", "gradlew.bat"); // 需要自动对齐 JDK 的构建命令名
    private static final Set<String> MAVEN_TOOLS = Set.of("mvn", "mvn.cmd", "mvnw", "mvnw.cmd"); // 需防增量编译清旧 class 的 Maven 命令名
    private static final String INCREMENTAL_OFF = "-Dmaven.compiler.useIncrementalCompilation=false"; // 关闭增量编译的 Maven 参数
    private static final Pattern LEADING_VERSION = Pattern.compile("^\\d+"); // 从版本号开头提取主版本数字
    private static final String VERSION_KEY = "JAVA_VERSION="; // JDK release 文件里的版本号键名
    private static final int MAX_JDK_DETECT_DEPTH = 8; // 向上追溯父 pom/gradle 时的最大目录层数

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

        /** 构造一次项目 JDK 对齐结果快照 */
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

        /** 项目明确要求了某版本，但当前生效 JDK 主版本和它不一致 */
        public boolean mismatched() {
            return requiredMajor > 0 && effectiveMajor > 0 && requiredMajor != effectiveMajor;
        }
    }

    /** 启动构建命令前补齐子进程 JAVA_HOME（不区分自构建，默认以当前 JVM 兜底） */
    public static void applyTo(Map<String, String> environment, List<String> command) {
        applyTo(environment, command, null, "", System.getProperty("java.home"));
    }

    /** 启动构建命令前对齐子进程 JAVA_HOME，并检测是否在自构建覆盖当前运行 classpath */
    public static void applyTo(Map<String, String> environment, List<String> command, Path workdir) {
        applyTo(environment, command, workdir, System.getProperty("java.class.path", ""),
                System.getProperty("java.home"));
    }

    /** 测试与包内入口：指定兜底 JDK 路径补齐子进程环境 */
    static void applyTo(Map<String, String> environment, List<String> command, String pilotJavaHome) {
        applyTo(environment, command, null, "", pilotJavaHome);
    }

    /** 测试与包内入口：指定运行期 classpath 与兜底 JDK 对齐环境 */
    static void applyTo(Map<String, String> environment, List<String> command, Path workdir, String classpath,
            String pilotJavaHome) {
        applyTo(environment, command, workdir, classpath, pilotJavaHome, ProjectToolchainResolver::findInstalledJdk);
    }

    /**
     * 给 Maven/Gradle 子进程挑选合适的 JAVA_HOME。
     * 普通项目优先按 pom/gradle 声明的 JDK 版本对齐；自构建 Pilot 自己时必须保证 JDK 不低于当前运行版本，避免把运行中的 class 编译降级。
     */
    static void applyTo(Map<String, String> environment, List<String> command, Path workdir, String classpath,
            String pilotJavaHome, IntFunction<Optional<Path>> jdkFinder) {
        // 非构建命令或入参缺失，直接跳过不动环境变量
        if (environment == null || command == null || command.isEmpty() || !isBuildTool(command)) {
            return;
        }

        // 先判断是否在自构建；非自构建项目如果已经按项目声明精确对齐到目标 JDK 就直接收工
        boolean selfBuild = workdir != null && writesIntoRunningClasspath(workdir, classpath);
        if (workdir != null && !selfBuild && alignProjectJdk(environment, workdir, jdkFinder).aligned()) return;

        // 校验兜底的 Pilot JDK 本身带不带 javac，不带编译器的话切换了也没法跑构建
        if (!hasCompiler(pilotJavaHome)) {
            return;
        }
        int pilotFeature = feature(pilotJavaHome);
        if (pilotFeature <= 0) {
            return;
        }

        // 用户已配的 JAVA_HOME 只要有效（且自构建时版本不低于当前 JVM），就尊重用户配置不覆盖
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

    /**
     * 实际执行项目 JDK 对齐：先看当前 JAVA_HOME 是否已经吻合，不吻合再去本机已安装 JDK 里找匹配版本。
     */
    static JdkAlignment alignProjectJdk(Map<String, String> environment, Path projectDir,
            IntFunction<Optional<Path>> jdkFinder) {
        // 缺少环境或目录，或者项目本身没声明目标 Java 版本，原样返回当前生效版本
        if (environment == null || projectDir == null) {
            return new JdkAlignment(0, effectiveJavaMajor(environment), false, null);
        }
        OptionalInt required = detectProjectJavaMajor(projectDir);
        if (required.isEmpty()) {
            return new JdkAlignment(0, effectiveJavaMajor(environment), false, null);
        }

        // 现有 JAVA_HOME 已经带 javac 且主版本刚好对得上，只需把它的 bin 前置到 PATH 即可
        int target = required.getAsInt();
        String javaHomeKey = findKey(environment, "JAVA_HOME");
        String existingJavaHome = environment.get(javaHomeKey);
        if (hasCompiler(existingJavaHome) && feature(existingJavaHome) == target) {
            Path existingPath = Path.of(existingJavaHome.strip()).toAbsolutePath().normalize();
            prependJavaBin(environment, existingPath.resolve("bin"));
            return new JdkAlignment(target, target, true, existingPath);
        }

        // 否则按目标主版本在本机已安装的 JDK 里查一套带 javac 的并切换过去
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
        if (environment == null) return Runtime.version().feature();
        String existing = environment.get(findKey(environment, "JAVA_HOME"));
        int detected = feature(existing);
        return detected > 0 ? detected : Runtime.version().feature();
    }

    /**
     * 沿项目目录向上探测最近的 Java 版本声明（支持多模块子目录继承父 pom.xml / build.gradle）
     */
    public static OptionalInt detectProjectJavaMajor(Path projectDir) {
        if (projectDir == null) {
            return OptionalInt.empty();
        }
        // 传进来的是具体文件时，先退回它所在的目录再向上爬
        Path cursor = Files.isDirectory(projectDir)
                ? projectDir.toAbsolutePath().normalize()
                : projectDir.toAbsolutePath().normalize().getParent();

        // 逐级向上查最近的 pom.xml / build.gradle / .java-version 等声明，最多爬 8 层防跑出项目树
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

    /** 自构建场景下往 MAVEN_ARGS 前置关闭增量编译参数，防止编译失败删掉正在运行的 class */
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

    /** 同时更新 JAVA_HOME 并把对应的 bin 目录前置到 PATH，确保命令行查到的 java/javac 一致 */
    private static void applyJavaHomeToEnv(Map<String, String> environment, String javaHome) {
        String javaHomeKey = findKey(environment, "JAVA_HOME");
        environment.put(javaHomeKey, javaHome);
        prependJavaBin(environment, Path.of(javaHome, "bin"));
    }

    /** 把指定 JDK 的 bin 目录插到 PATH 最前面（已经在最前面就不重复拼） */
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

    /** 判断当前 JVM 正在加载的 classpath 目录有没有落在工作目录里（也就是在自构建自己） */
    private static boolean writesIntoRunningClasspath(Path workdir, String classpath) {
        Path root = workdir.toAbsolutePath().normalize();
        for (String entry : classpath.split(File.pathSeparator)) {
            if (entry == null || entry.isBlank()) continue;
            if (isSubdirectoryOf(entry, root)) return true;
        }
        return false;
    }

    /** 安全判断单个 classpath 项是否为工作目录下的实际子目录 */
    private static boolean isSubdirectoryOf(String entry, Path root) {
        try {
            Path dir = Path.of(entry).toAbsolutePath().normalize();
            return Files.isDirectory(dir) && dir.startsWith(root);
        } catch (InvalidPathException ignored) {
            // 非文件系统路径不参与判断
            return false;
        }
    }

    /** 检查命令行里是否出现目标构建工具（支持 shell 包装后的脚本字符串） */
    private static boolean containsTool(List<String> command, Set<String> tools) {
        for (String token : command) {
            if (token != null && tokenContainsTool(token, tools)) return true;
        }
        return false;
    }

    /** 把命令片段按路径和符号拆开，兼容 Windows 的 .cmd/.bat 后缀匹配工具名 */
    private static boolean tokenContainsTool(String token, Set<String> tools) {
        for (String part : token.split("[^A-Za-z0-9._-]+")) {
            String name = part.toLowerCase(Locale.ROOT);
            if (name.endsWith(".cmd") || name.endsWith(".bat")) name = name.substring(0, name.length() - 4);
            if (tools.contains(name)) return true;
        }
        return false;
    }

    /** 校验 JAVA_HOME 至少指向一个带 java 可执行文件的目录 */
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

    /** 校验目录同时存在 java 与 javac，排除只有 JRE 跑不了编译的情况 */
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

    /** 从 JDK 根目录的 release 文件中读取主版本号（读不到返回 0） */
    private static int feature(String javaHome) {
        if (javaHome == null || javaHome.isBlank()) return 0;
        for (String line : readReleaseLines(javaHome)) {
            String text = line.strip();
            if (!text.startsWith(VERSION_KEY)) continue;
            return parseFeature(text.substring(VERSION_KEY.length()).replace("\"", "").strip());
        }
        return 0;
    }

    /** 安全读取 JDK release 文件的全部文本行，文件缺失或路径异常时返回空列表 */
    private static List<String> readReleaseLines(String javaHome) {
        try {
            Path release = Path.of(javaHome.strip(), "release");
            return Files.isRegularFile(release) ? Files.readAllLines(release, StandardCharsets.UTF_8) : List.of();
        } catch (IOException | InvalidPathException e) {
            return List.of();
        }
    }

    /** 把 "1.8.0_402" 或 "21.0.3" 这类版本串归一化成主版本整数（8 / 21） */
    private static int parseFeature(String version) {
        String normalized = version.startsWith("1.") ? version.substring(2) : version;
        Matcher matcher = LEADING_VERSION.matcher(normalized);
        return matcher.find() ? Integer.parseInt(matcher.group()) : 0;
    }

    /** 忽略大小写查找环境变量已有键名，避免在 Windows 上同时出现 Path 和 PATH */
    private static String findKey(Map<String, String> environment, String fallback) {
        for (String key : environment.keySet()) {
            if (fallback.equalsIgnoreCase(key)) {
                return key;
            }
        }
        return fallback;
    }
}
