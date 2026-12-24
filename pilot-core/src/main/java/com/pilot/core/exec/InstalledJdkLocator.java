package com.pilot.core.exec;

import com.pilot.core.util.HostOs;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * 跨平台本地已安装 JDK 定位器：按目标主版本扫描 macOS / Windows / Linux 标准安装目录与用户 JDK 目录，
 * 通过 release 文件与 javac 存在性校验实现零子进程开销匹配。
 */
@Slf4j
final class InstalledJdkLocator {

    private static final int MAX_JDK_DIR_ENTRIES = 64; // 单个父目录下最多扫多少个子目录，防异常目录拖慢启动
    private static final String RELEASE_VERSION_KEY = "JAVA_VERSION="; // JDK release 文件里的版本号字段前缀
    private static final Map<String, Optional<Path>> JDK_MATCH_CACHE = new ConcurrentHashMap<>(); // 按主版本与平台缓存查找结果

    private InstalledJdkLocator() {
    }

    /** 按当前操作系统定位指定主版本的本机 JDK 根目录 */
    static Optional<Path> findInstalledJdk(int requiredMajor) {
        return findInstalledJdk(requiredMajor, HostOs.isWindows(), HostOs.isMac(), userHomePath(), List.of());
    }

    /** 支持注入平台标记与额外搜索目录的重载；常规调用走进程内缓存避免重复扫盘 */
    static Optional<Path> findInstalledJdk(int requiredMajor, boolean windows, boolean mac, Path userHome,
            List<Path> extraSearchRoots) {
        if (requiredMajor <= 0) {
            return Optional.empty();
        }
        if (extraSearchRoots == null || extraSearchRoots.isEmpty()) {
            String cacheKey = requiredMajor + "|" + windows + "|" + mac + "|" + (userHome == null ? "" : userHome);
            return JDK_MATCH_CACHE.computeIfAbsent(cacheKey,
                    k -> scanForJdk(requiredMajor, windows, mac, userHome, List.of()));
        }
        return scanForJdk(requiredMajor, windows, mac, userHome, extraSearchRoots);
    }

    /**
     * 读取指定 JDK 目录 release 文件中的 Java 主版本号（支持 1.8 -> 8 与 11/17/21/25）
     */
    static int readJdkMajor(Path javaHome) {
        if (javaHome == null) {
            return -1;
        }
        // 只读有界大小的 release 文件，避免误读大文件或吊死在慢盘
        Path release = javaHome.resolve("release");
        if (!Files.isRegularFile(release)) {
            return -1;
        }
        String text = ProjectToolchainResolver.readBounded(release);
        if (text.isEmpty()) {
            return -1;
        }

        // 逐行找到 JAVA_VERSION= 这一行并解析成主版本号，读不到返回 -1
        int start = 0;
        while (start < text.length()) {
            int end = text.indexOf('\n', start);
            int lineEnd = end < 0 ? text.length() : end;
            String line = text.substring(start, lineEnd).strip();
            if (line.startsWith(RELEASE_VERSION_KEY)) {
                String value = ProjectToolchainResolver.unquote(line.substring(RELEASE_VERSION_KEY.length()).strip());
                return ProjectToolchainResolver.parseJavaMajorToken(value).orElse(-1);
            }
            start = end < 0 ? text.length() : end + 1;
        }
        return -1;
    }

    /** 按平台常见安装位置收集候选 JDK 目录，找到第一个同时带 javac 且主版本吻合的就返回 */
    private static Optional<Path> scanForJdk(int requiredMajor, boolean windows, boolean mac, Path userHome,
            List<Path> extraSearchRoots) {
        List<Path> candidates = new ArrayList<>();
        // 1. 先收调用方或测试显式指定的搜索根目录
        if (extraSearchRoots != null) {
            for (Path root : extraSearchRoots) {
                collectJdkCandidates(root, mac, candidates);
            }
        }

        // 2. 按当前操作系统追加标准 JDK 安装路径（系统目录、sdkman/asdf/scoop、Homebrew 等）
        if (mac) {
            collectJdkCandidates(Path.of("/Library/Java/JavaVirtualMachines"), true, candidates);
            if (userHome != null) {
                collectJdkCandidates(userHome.resolve("Library/Java/JavaVirtualMachines"), true, candidates);
                collectJdkCandidates(userHome.resolve(".sdkman/candidates/java"), false, candidates);
                collectJdkCandidates(userHome.resolve(".jdks"), false, candidates);
            }
            candidates.add(Path.of("/opt/homebrew/opt/openjdk@" + requiredMajor + "/libexec/openjdk.jdk/Contents/Home"));
            candidates.add(Path.of("/usr/local/opt/openjdk@" + requiredMajor + "/libexec/openjdk.jdk/Contents/Home"));
        } else if (windows) {
            for (String base : List.of("C:\\Program Files\\Java", "C:\\Program Files\\Eclipse Adoptium",
                    "C:\\Program Files\\Microsoft", "C:\\Program Files\\Amazon Corretto", "C:\\Program Files\\Zulu")) {
                collectJdkCandidates(Path.of(base), false, candidates);
            }
            if (userHome != null) {
                collectJdkCandidates(userHome.resolve(".jdks"), false, candidates);
                collectJdkCandidates(userHome.resolve("scoop/apps"), false, candidates);
            }
        } else {
            collectJdkCandidates(Path.of("/usr/lib/jvm"), false, candidates);
            if (userHome != null) {
                collectJdkCandidates(userHome.resolve(".sdkman/candidates/java"), false, candidates);
                collectJdkCandidates(userHome.resolve(".asdf/installs/java"), false, candidates);
                collectJdkCandidates(userHome.resolve(".jdks"), false, candidates);
            }
        }

        // 3. 逐个核对带 javac 且主版本一致，零子进程开销直接返回规范化路径
        for (Path home : candidates) {
            if (hasCompiler(home, windows) && readJdkMajor(home) == requiredMajor) {
                return Optional.of(home.toAbsolutePath().normalize());
            }
        }
        return Optional.empty();
    }

    /** 把某个安装根目录本身或其下一级子目录加入候选列表 */
    private static void collectJdkCandidates(Path parent, boolean macBundleLayout, List<Path> out) {
        if (parent == null || !Files.isDirectory(parent)) return;
        if (Files.isRegularFile(parent.resolve("release"))) out.add(parent);
        for (Path child : listChildDirectories(parent)) {
            out.add(resolveCandidateHome(child, macBundleLayout));
        }
    }

    /** 按名称排序列出直接子目录并设数量上限，无权限读取时打调试日志跳过 */
    private static List<Path> listChildDirectories(Path parent) {
        try (Stream<Path> stream = Files.list(parent)) {
            return stream.filter(Files::isDirectory).sorted().limit(MAX_JDK_DIR_ENTRIES).toList();
        } catch (IOException | RuntimeException e) {
            log.debug("跳过不可读取的 JDK 目录 {}: {}", parent, e.getMessage());
            return List.of();
        }
    }

    /** 兼容 macOS 的 *.jdk/Contents/Home 打包布局，不是 bundle 时直接返回子目录本身 */
    private static Path resolveCandidateHome(Path child, boolean macBundleLayout) {
        if (!macBundleLayout) return child;
        Path macHome = child.resolve("Contents").resolve("Home");
        return Files.isDirectory(macHome) ? macHome : child;
    }

    /** 确认候选目录同时具备 java 和 javac，过滤掉仅含运行时的 JRE */
    private static boolean hasCompiler(Path home, boolean windows) {
        if (home == null) {
            return false;
        }
        Path bin = home.resolve("bin");
        return Files.isRegularFile(bin.resolve(windows ? "java.exe" : "java"))
                && Files.isRegularFile(bin.resolve(windows ? "javac.exe" : "javac"));
    }

    /** 安全读取当前用户家目录，系统属性缺失或路径非法时返回 null */
    private static Path userHomePath() {
        String home = System.getProperty("user.home", "");
        if (home.isBlank()) {
            return null;
        }
        try {
            return Path.of(home);
        } catch (InvalidPathException ignored) {
            return null;
        }
    }
}
