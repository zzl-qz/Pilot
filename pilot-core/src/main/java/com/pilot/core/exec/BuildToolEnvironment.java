package com.pilot.core.exec;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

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
    private static final int MAX_JDK_DETECT_DEPTH = 8;
    private static final long MAX_BUILD_MANIFEST_BYTES = 256L * 1024;
    private static final Pattern POM_LOMBOK_VERSION =
        Pattern.compile("<lombok\\.version>\\s*([0-9][0-9A-Za-z._-]*)\\s*</lombok\\.version>");
    private static final Pattern GRADLE_LOMBOK_VERSION =
        Pattern.compile("org\\.projectlombok:lombok:([0-9][0-9A-Za-z._-]*)");

    /** 项目 JDK 对齐结果：便于调用方感知目标版本是否已对齐或本机缺失。 */
    public record JdkAlignment(int requiredMajor, int effectiveMajor, boolean aligned, Path resolvedHome) {
        public boolean mismatched() {
            return requiredMajor > 0 && effectiveMajor > 0 && requiredMajor != effectiveMajor;
        }
    }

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
     * 按项目声明的目标 Java 主版本自动对齐子进程 {@code JAVA_HOME} 与 {@code PATH}（供本地诊断与 LSP 共用）。
     *
     * <p>若当前环境变量已指向匹配版本 JDK 则直接复用；否则从本机标准 JDK 目录查找并切换。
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

    /** 读取当前环境将使用的 JDK 主版本号（优先 {@code JAVA_HOME}，缺失时回退当前 JVM）。 */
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

    /** 沿项目目录向上探测最近的 Java 版本声明（支持多模块子目录继承父 pom.xml / build.gradle）。 */
    public static OptionalInt detectProjectJavaMajor(Path projectDir) {
        if (projectDir == null) {
            return OptionalInt.empty();
        }
        Path cursor = Files.isDirectory(projectDir) ? projectDir.toAbsolutePath().normalize()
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

    /** 探测 Java 项目是否依赖 Lombok，并从 ~/.m2 或 ~/.gradle 缓存定位 lombok-*.jar 供 jdtls 注入 -javaagent。 */
    public static Path findLombokJar(Path projectRoot) {
        String home = System.getProperty("user.home", "");
        if (home.isBlank()) {
            return null;
        }
        try {
            Path userHome = Path.of(home);
            return findLombokJar(projectRoot, userHome.resolve(".m2/repository"), userHome.resolve(".gradle/caches"));
        } catch (InvalidPathException ignored) {
            return null;
        }
    }

    public static Path findLombokJar(Path projectRoot, Path m2Repo, Path gradleCache) {
        String version = detectProjectLombokVersion(projectRoot);
        if (version == null) {
            return null;
        }
        if (m2Repo != null) {
            Path base = m2Repo.resolve("org/projectlombok/lombok");
            Path exact = version.isEmpty() ? null : base.resolve(version).resolve("lombok-" + version + ".jar");
            if (exact != null && Files.isRegularFile(exact)) {
                return exact;
            }
            Path latestM2 = findLatestLombokJarInDir(base, 2);
            if (latestM2 != null) {
                return latestM2;
            }
        }
        if (gradleCache != null) {
            Path base = gradleCache.resolve("modules-2/files-2.1/org.projectlombok/lombok");
            Path exact = version.isEmpty() ? null : findLatestLombokJarInDir(base.resolve(version), 2);
            return exact != null ? exact : findLatestLombokJarInDir(base, 3);
        }
        return null;
    }

    private static String detectProjectLombokVersion(Path projectRoot) {
        if (projectRoot == null || !Files.isDirectory(projectRoot)) {
            return null;
        }
        boolean found = false;
        for (String name : List.of("pom.xml", "build.gradle.kts", "build.gradle")) {
            String text = readManifestBounded(projectRoot.resolve(name));
            if (text.isEmpty() || (!text.contains("org.projectlombok") && !text.contains("lombok"))) {
                continue;
            }
            found = true;
            Matcher m = (name.equals("pom.xml") ? POM_LOMBOK_VERSION : GRADLE_LOMBOK_VERSION).matcher(text);
            if (m.find()) {
                return m.group(1).strip();
            }
            int idx = text.indexOf("<artifactId>lombok</artifactId>");
            int vStart = idx >= 0 ? text.indexOf("<version>", idx) : -1;
            int vEnd = vStart >= 0 ? text.indexOf("</version>", vStart + 9) : -1;
            if (vStart >= 0 && vEnd > vStart && vStart - idx < 200) {
                String ver = text.substring(vStart + 9, vEnd).strip();
                if (!ver.isEmpty() && !ver.startsWith("${")) {
                    return ver;
                }
            }
        }
        return found ? "" : null;
    }

    private static Path findLatestLombokJarInDir(Path dir, int maxDepth) {
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        try (Stream<Path> walk = Files.walk(dir, maxDepth)) {
            return walk.filter(Files::isRegularFile).filter(p -> {
                String n = p.getFileName().toString();
                return n.startsWith("lombok-") && n.endsWith(".jar") && !n.endsWith("-sources.jar")
                    && !n.endsWith("-javadoc.jar");
            }).max(Comparator.comparing(p -> p.getFileName().toString())).orElse(null);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static String readManifestBounded(Path file) {
        try {
            return Files.isRegularFile(file) && Files.size(file) <= MAX_BUILD_MANIFEST_BYTES
                ? Files.readString(file, StandardCharsets.UTF_8) : "";
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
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
