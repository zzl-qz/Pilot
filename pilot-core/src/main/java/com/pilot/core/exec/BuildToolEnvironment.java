package com.pilot.core.exec;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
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
 * <p>外部 JAVA_HOME 比 Pilot 自身的 JDK 旧时（典型是用 JDK 21 编 {@code release 25} 的模块），Maven 会先按上次的
 * 产出清单删掉模块旧 class 再编译，然后失败，正在运行的服务随即 {@code NoClassDefFoundError}。这里只在「外部 JDK
 * 更旧」时改用 Pilot 自己的 JDK；用户配置的更新版本保持不动，非构建命令完全不碰。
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
        applyTo(environment, command, System.getProperty("java.home"));
    }

    static void applyTo(Map<String, String> environment, List<String> command, String pilotJavaHome) {
        if (environment == null || command == null || command.isEmpty() || !isBuildTool(command))
            return;
        if (!hasCompiler(pilotJavaHome))
            return;
        int pilotFeature = feature(pilotJavaHome);
        if (pilotFeature <= 0)
            return;
        String javaHomeKey = findKey(environment, "JAVA_HOME");
        if (feature(environment.get(javaHomeKey)) >= pilotFeature)
            return;
        environment.put(javaHomeKey, pilotJavaHome);
        String bin = Path.of(pilotJavaHome, "bin").toString();
        String pathKey = findKey(environment, "PATH");
        String current = environment.getOrDefault(pathKey, "");
        environment.put(pathKey, current.isBlank() ? bin : bin + File.pathSeparator + current);
    }

    /**
     * 命中「构建产物就是 Pilot 自己正在加载的类目录」时关掉 Maven 增量编译。
     *
     * <p>maven-compiler-plugin 增量编译会先删掉模块上一批 class 再全量重编；构建一旦失败或被打断，模块输出就被掏空，
     * 仍在运行的服务随后 {@code NoClassDefFoundError}。关掉增量后失败只会留下旧 class，不会破坏在跑的服务。
     *
     * @param workdir 命令工作目录；只有它能覆盖到 Pilot 的 classpath 目录时才介入
     */
    public static List<String> protectRunningClasspath(List<String> command, Path workdir) {
        return protectRunningClasspath(command, workdir, System.getProperty("java.class.path", ""));
    }

    static List<String> protectRunningClasspath(List<String> command, Path workdir, String classpath) {
        if (command == null || command.isEmpty() || workdir == null)
            return command;
        if (!containsTool(command, MAVEN_TOOLS) || command.contains(INCREMENTAL_OFF))
            return command;
        if (!writesIntoRunningClasspath(workdir, classpath))
            return command;
        ArrayList<String> protectedCommand = new ArrayList<>(command);
        protectedCommand.add(INCREMENTAL_OFF);
        return protectedCommand;
    }

    private static boolean writesIntoRunningClasspath(Path workdir, String classpath) {
        Path root = workdir.toAbsolutePath().normalize();
        for (String entry : classpath.split(File.pathSeparator)) {
            if (entry == null || entry.isBlank())
                continue;
            try {
                Path dir = Path.of(entry).toAbsolutePath().normalize();
                if (Files.isDirectory(dir) && dir.startsWith(root))
                    return true;
            } catch (InvalidPathException ignored) {
                // 非文件系统路径（例如 URL）不参与判断
            }
        }
        return false;
    }

    static boolean isBuildTool(List<String> command) {
        return containsTool(command, BUILD_TOOLS);
    }

    private static boolean containsTool(List<String> command, Set<String> tools) {
        for (String token : command) {
            if (token == null)
                continue;
            String name = token.strip();
            int cut = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
            if (cut >= 0)
                name = name.substring(cut + 1);
            if (tools.contains(name.toLowerCase(Locale.ROOT)))
                return true;
        }
        return false;
    }

    private static boolean hasCompiler(String javaHome) {
        if (javaHome == null || javaHome.isBlank())
            return false;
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
        if (javaHome == null || javaHome.isBlank())
            return 0;
        try {
            Path release = Path.of(javaHome.strip(), "release");
            if (!Files.isRegularFile(release))
                return 0;
            for (String line : Files.readAllLines(release, StandardCharsets.UTF_8)) {
                String text = line.strip();
                if (!text.startsWith(VERSION_KEY))
                    continue;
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
            if (fallback.equalsIgnoreCase(key))
                return key;
        }
        return fallback;
    }
}
