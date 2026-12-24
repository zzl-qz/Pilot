package com.pilot.core.exec;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Lombok 依赖探测与本地 JAR 定位器：扫描 pom.xml / build.gradle 声明并从 Maven / Gradle 本地缓存查找
 * lombok-*.jar，供 jdtls 等 Java LSP 注入 -javaagent。
 */
final class LombokJarLocator {

    private static final long MAX_BUILD_MANIFEST_BYTES = 256L * 1024;
    private static final Pattern POM_LOMBOK_VERSION = Pattern
            .compile("<lombok\\.version>\\s*([0-9][0-9A-Za-z._-]*)\\s*</lombok\\.version>");
    private static final Pattern GRADLE_LOMBOK_VERSION = Pattern
            .compile("org\\.projectlombok:lombok:([0-9][0-9A-Za-z._-]*)");

    private LombokJarLocator() {
    }

    static Path findLombokJar(Path projectRoot) {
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

    static Path findLombokJar(Path projectRoot, Path m2Repo, Path gradleCache) {
        String version = detectProjectLombokVersion(projectRoot);
        if (version == null) return null;
        Path inM2 = findInM2Repo(m2Repo, version);
        if (inM2 != null) return inM2;
        return findInGradleCache(gradleCache, version);
    }

    private static Path findInM2Repo(Path m2Repo, String version) {
        if (m2Repo == null) return null;
        Path base = m2Repo.resolve("org/projectlombok/lombok");
        Path exact = version.isEmpty() ? null : base.resolve(version).resolve("lombok-" + version + ".jar");
        if (exact != null && Files.isRegularFile(exact)) return exact;
        return findLatestLombokJarInDir(base, 2);
    }

    private static Path findInGradleCache(Path gradleCache, String version) {
        if (gradleCache == null) return null;
        Path base = gradleCache.resolve("modules-2/files-2.1/org.projectlombok/lombok");
        Path exact = version.isEmpty() ? null : findLatestLombokJarInDir(base.resolve(version), 2);
        return exact != null ? exact : findLatestLombokJarInDir(base, 3);
    }

    private static String detectProjectLombokVersion(Path projectRoot) {
        if (projectRoot == null || !Files.isDirectory(projectRoot)) return null;
        boolean found = false;
        for (String name : List.of("pom.xml", "build.gradle.kts", "build.gradle")) {
            String text = readManifestBounded(projectRoot.resolve(name));
            if (text.isEmpty() || (!text.contains("org.projectlombok") && !text.contains("lombok"))) continue;
            found = true;
            String version = extractLombokVersion(name, text);
            if (version != null) return version;
        }
        return found ? "" : null;
    }

    private static String extractLombokVersion(String manifestName, String text) {
        Matcher matcher = ("pom.xml".equals(manifestName) ? POM_LOMBOK_VERSION : GRADLE_LOMBOK_VERSION).matcher(text);
        if (matcher.find()) return matcher.group(1).strip();
        int idx = text.indexOf("<artifactId>lombok</artifactId>");
        int vStart = idx >= 0 ? text.indexOf("<version>", idx) : -1;
        int vEnd = vStart >= 0 ? text.indexOf("</version>", vStart + 9) : -1;
        if (vStart < 0 || vEnd <= vStart || vStart - idx >= 200) return null;
        String ver = text.substring(vStart + 9, vEnd).strip();
        return !ver.isEmpty() && !ver.startsWith("${") ? ver : null;
    }

    private static Path findLatestLombokJarInDir(Path dir, int maxDepth) {
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        try (Stream<Path> walk = Files.walk(dir, maxDepth)) {
            return walk.filter(Files::isRegularFile)
                    .filter(p -> {
                        String name = p.getFileName().toString();
                        return name.startsWith("lombok-")
                                && name.endsWith(".jar")
                                && !name.endsWith("-sources.jar")
                                && !name.endsWith("-javadoc.jar");
                    })
                    .max(Comparator.comparing(p -> p.getFileName().toString()))
                    .orElse(null);
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private static String readManifestBounded(Path file) {
        try {
            return Files.isRegularFile(file) && Files.size(file) <= MAX_BUILD_MANIFEST_BYTES
                    ? Files.readString(file, StandardCharsets.UTF_8)
                    : "";
        } catch (IOException | RuntimeException ignored) {
            return "";
        }
    }
}
