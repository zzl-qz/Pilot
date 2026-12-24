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

    private static final long MAX_BUILD_MANIFEST_BYTES = 256L * 1024; // 构建清单读取上限（256KB），防误读超大文件
    private static final Pattern POM_LOMBOK_VERSION = Pattern
            .compile("<lombok\\.version>\\s*([0-9][0-9A-Za-z._-]*)\\s*</lombok\\.version>"); // pom.xml 属性里的 lombok 版本
    private static final Pattern GRADLE_LOMBOK_VERSION = Pattern
            .compile("org\\.projectlombok:lombok:([0-9][0-9A-Za-z._-]*)"); // Gradle 坐标里的 lombok 版本

    private LombokJarLocator() {
    }

    /** 使用当前用户默认的 ~/.m2 和 ~/.gradle 缓存定位项目所需的 lombok.jar */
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

    /** 先确认项目真的用到了 Lombok，再依次去 Maven 本地仓库和 Gradle 缓存里找对应 JAR */
    static Path findLombokJar(Path projectRoot, Path m2Repo, Path gradleCache) {
        String version = detectProjectLombokVersion(projectRoot);
        if (version == null) return null;
        Path inM2 = findInM2Repo(m2Repo, version);
        if (inM2 != null) return inM2;
        return findInGradleCache(gradleCache, version);
    }

    /** 优先按精确版本定位 ~/.m2 下的 lombok JAR，找不到时退化为目录下最新版本 */
    private static Path findInM2Repo(Path m2Repo, String version) {
        if (m2Repo == null) return null;
        Path base = m2Repo.resolve("org/projectlombok/lombok");
        Path exact = version.isEmpty() ? null : base.resolve(version).resolve("lombok-" + version + ".jar");
        if (exact != null && Files.isRegularFile(exact)) return exact;
        return findLatestLombokJarInDir(base, 2);
    }

    /** 按 Gradle modules-2 缓存布局先找精确版本，找不到再放宽到最新版本 */
    private static Path findInGradleCache(Path gradleCache, String version) {
        if (gradleCache == null) return null;
        Path base = gradleCache.resolve("modules-2/files-2.1/org.projectlombok/lombok");
        Path exact = version.isEmpty() ? null : findLatestLombokJarInDir(base.resolve(version), 2);
        return exact != null ? exact : findLatestLombokJarInDir(base, 3);
    }

    /** 扫描根构建文件判断是否依赖 Lombok：返回版本号，确认依赖但版本未写死时返回空串，未依赖返回 null */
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

    /** 从构建脚本文本提取字面量版本号；遇到 ${...} 占位符等无法静态确定的情况返回 null */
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

    /** 在指定缓存目录有限深度内挑出文件名最大的主 JAR，排除 sources/javadoc 附件包 */
    private static Path findLatestLombokJarInDir(Path dir, int maxDepth) {
        if (dir == null || !Files.isDirectory(dir)) {
            return null;
        }
        // 只保留标准 lombok-<ver>.jar，按字典序取最新版本作为兜底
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

    /** 有界读取单个构建清单文本，文件不存在或超出大小上限时返回空串 */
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
