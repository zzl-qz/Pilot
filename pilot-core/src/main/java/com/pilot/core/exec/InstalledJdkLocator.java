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

    private static final int MAX_JDK_DIR_ENTRIES = 64;
    private static final String RELEASE_VERSION_KEY = "JAVA_VERSION=";
    private static final Map<String, Optional<Path>> JDK_MATCH_CACHE = new ConcurrentHashMap<>(); // 按主版本与平台缓存查找结果

    private InstalledJdkLocator() {
    }

    static Optional<Path> findInstalledJdk(int requiredMajor) {
        return findInstalledJdk(requiredMajor, HostOs.isWindows(), HostOs.isMac(), userHomePath(), List.of());
    }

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
        Path release = javaHome.resolve("release");
        if (!Files.isRegularFile(release)) {
            return -1;
        }
        String text = ProjectToolchainResolver.readBounded(release);
        if (text.isEmpty()) {
            return -1;
        }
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

    private static Optional<Path> scanForJdk(int requiredMajor, boolean windows, boolean mac, Path userHome,
            List<Path> extraSearchRoots) {
        List<Path> candidates = new ArrayList<>();
        if (extraSearchRoots != null) {
            for (Path root : extraSearchRoots) {
                collectJdkCandidates(root, mac, candidates);
            }
        }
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
        for (Path home : candidates) {
            if (hasCompiler(home, windows) && readJdkMajor(home) == requiredMajor) {
                return Optional.of(home.toAbsolutePath().normalize());
            }
        }
        return Optional.empty();
    }

    private static void collectJdkCandidates(Path parent, boolean macBundleLayout, List<Path> out) {
        if (parent == null || !Files.isDirectory(parent)) return;
        if (Files.isRegularFile(parent.resolve("release"))) out.add(parent);
        for (Path child : listChildDirectories(parent)) {
            out.add(resolveCandidateHome(child, macBundleLayout));
        }
    }

    private static List<Path> listChildDirectories(Path parent) {
        try (Stream<Path> stream = Files.list(parent)) {
            return stream.filter(Files::isDirectory).sorted().limit(MAX_JDK_DIR_ENTRIES).toList();
        } catch (IOException | RuntimeException e) {
            log.debug("跳过不可读取的 JDK 目录 {}: {}", parent, e.getMessage());
            return List.of();
        }
    }

    private static Path resolveCandidateHome(Path child, boolean macBundleLayout) {
        if (!macBundleLayout) return child;
        Path macHome = child.resolve("Contents").resolve("Home");
        return Files.isDirectory(macHome) ? macHome : child;
    }

    private static boolean hasCompiler(Path home, boolean windows) {
        if (home == null) {
            return false;
        }
        Path bin = home.resolve("bin");
        return Files.isRegularFile(bin.resolve(windows ? "java.exe" : "java"))
                && Files.isRegularFile(bin.resolve(windows ? "javac.exe" : "javac"));
    }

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
