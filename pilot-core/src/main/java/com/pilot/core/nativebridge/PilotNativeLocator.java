package com.pilot.core.nativebridge;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.pilot.core.util.HostOs;
import com.pilot.core.util.PilotTemp;
import com.pilot.core.util.Sha256;

/**
 * 跨平台原生动态库（{@code pilot_core_native}）与原生执行器（{@code pilot-exec}）路径发现。
 *
 * <p>仅从可信位置发现原生产物：显式系统属性/环境变量、Pilot 自身安装目录（{@code codeSource} 旁
 * {@code native/<os>-<arch>/}）、数据目录（{@code PILOT_DATA_DIR/native/<os>-<arch>/}），
 * 以及本地 Maven 开发态 {@code target/classes} 对应的同源仓库构建目录；绝不扫描不受信任的当前工作目录
 * {@code user.dir}，防范 CWE-426 恶意库劫持。
 */
public final class PilotNativeLocator {
    public static final String PROP_NATIVE_ENABLED = "pilot.native.enabled";
    public static final String ENV_NATIVE_ENABLED = "PILOT_NATIVE_ENABLED";
    public static final String PROP_EXEC_ENABLED = "pilot.native.exec.enabled";
    public static final String ENV_EXEC_ENABLED = "PILOT_NATIVE_EXEC_ENABLED";
    public static final String PROP_NATIVE_LIB = "pilot.native.lib";
    public static final String ENV_NATIVE_LIB = "PILOT_NATIVE_LIB";
    public static final String PROP_NATIVE_EXEC = "pilot.native.exec";
    public static final String ENV_NATIVE_EXEC = "PILOT_NATIVE_EXEC";
    public static final String PROP_NATIVE_DIR = "pilot.native.dir";
    public static final String ENV_NATIVE_DIR = "PILOT_NATIVE_DIR";
    private static final Logger LOG = LoggerFactory.getLogger(PilotNativeLocator.class);
    private static final Object EXEC_CACHE_LOCK = new Object();
    private static final Object EXTRACT_LOCK = new Object();

    private record ExecCache(String configKey, Path path) {
    }

    private static volatile ExecCache cachedExec;

    private PilotNativeLocator() {
    }

    /** 重置可执行文件发现缓存（仅供测试在切换系统属性或临时路径时调用）。 */
    public static void resetForTests() {
        synchronized (EXEC_CACHE_LOCK) {
            cachedExec = null;
        }
    }

    /** 总开关：默认开启，显式设为 {@code false} 时强制走 Java 回退路径（便于单测与排障）。 */
    public static boolean isNativeEnabled() {
        return readBooleanFlag(PROP_NATIVE_ENABLED, ENV_NATIVE_ENABLED, true);
    }

    /** {@code pilot-exec} 执行器开关：默认随总开关开启，也可单独关闭。 */
    public static boolean isExecEnabled() {
        return isNativeEnabled() && readBooleanFlag(PROP_EXEC_ENABLED, ENV_EXEC_ENABLED, true);
    }

    /** 当前平台的动态库标准文件名。 */
    public static String sharedLibraryFileName() {
        if (HostOs.isWindows()) {
            return "pilot_core_native.dll";
        }
        if (HostOs.isMac()) {
            return "libpilot_core_native.dylib";
        }
        return "libpilot_core_native.so";
    }

    /** 当前平台的 {@code pilot-exec} 可执行文件名。 */
    public static String execBinaryFileName() {
        return HostOs.isWindows() ? "pilot-exec.exe" : "pilot-exec";
    }

    /** 规范化平台架构标识（例如 {@code darwin-arm64}、{@code linux-x64}、{@code win32-x64}）；未受支持架构明确标为 unsupported。 */
    public static String platformTriple() {
        return platformTriple(HostOs.isWindows(), HostOs.isMac(), System.getProperty("os.arch", ""));
    }

    static String platformTriple(boolean windows, boolean mac, String rawArch) {
        String os = windows ? "win32" : (mac ? "darwin" : "linux");
        String normalized = rawArch == null ? "" : rawArch.strip().toLowerCase(Locale.ROOT);
        String arch;
        if ("aarch64".equals(normalized) || "arm64".equals(normalized)) {
            arch = "arm64";
        } else if ("amd64".equals(normalized) || "x86_64".equals(normalized) || "x64".equals(normalized)) {
            arch = "x64";
        } else {
            arch = normalized.isBlank() ? "unsupported" : "unsupported-" + normalized;
        }
        return os + "-" + arch;
    }

    static boolean isSupportedTriple(String triple) {
        return triple != null && !triple.contains("unsupported");
    }

    /** 返回影响动态库路径解析的配置指纹（纯内存读取，供 {@link PilotNativeLibrary} 避免热路径重复磁盘 stat）。 */
    static String libraryConfigKey() {
        return nullSafe(firstNonBlank(System.getProperty(PROP_NATIVE_LIB), System.getenv(ENV_NATIVE_LIB))) + "\0"
            + nullSafe(firstNonBlank(System.getProperty(PROP_NATIVE_DIR), System.getenv(ENV_NATIVE_DIR))) + "\0"
            + nullSafe(firstNonBlank(System.getProperty("pilot.data.dir"), System.getenv("PILOT_DATA_DIR")));
    }

    private static String execConfigKey() {
        return nullSafe(firstNonBlank(System.getProperty(PROP_NATIVE_EXEC), System.getenv(ENV_NATIVE_EXEC))) + "\0"
            + nullSafe(firstNonBlank(System.getProperty(PROP_NATIVE_DIR), System.getenv(ENV_NATIVE_DIR))) + "\0"
            + nullSafe(firstNonBlank(System.getProperty("pilot.data.dir"), System.getenv("PILOT_DATA_DIR")));
    }

    /** 发现本机 {@code pilot_core_native} 动态库；未启用或不存在时返回空。 */
    public static Optional<Path> findSharedLibrary() {
        if (!isNativeEnabled()) {
            return Optional.empty();
        }
        String explicit = firstNonBlank(System.getProperty(PROP_NATIVE_LIB), System.getenv(ENV_NATIVE_LIB));
        if (explicit != null) {
            Path p = parsePathSafe(explicit);
            return p != null && Files.isRegularFile(p) ? Optional.of(p) : Optional.empty();
        }
        if (!isSupportedTriple(platformTriple())) {
            return Optional.empty();
        }
        return findFirstExisting(sharedLibraryFileName(), false);
    }

    /** 发现本机 {@code pilot-exec} 可执行文件（按配置缓存命中路径并在返回前校验文件仍可执行）；未启用或不存在时返回空。 */
    public static Optional<Path> findExecBinary() {
        if (!isExecEnabled()) {
            return Optional.empty();
        }
        String key = execConfigKey();
        ExecCache cached = cachedExec;
        if (cached != null && key.equals(cached.configKey())) {
            if (cached.path() == null) {
                return Optional.empty();
            }
            if (isUsableExecutable(cached.path())) {
                return Optional.of(cached.path());
            }
        }
        synchronized (EXEC_CACHE_LOCK) {
            ExecCache current = cachedExec;
            if (current != null && key.equals(current.configKey())) {
                if (current.path() == null) {
                    return Optional.empty();
                }
                if (isUsableExecutable(current.path())) {
                    return Optional.of(current.path());
                }
            }
            Path resolved = resolveExecBinaryUncached();
            cachedExec = new ExecCache(key, resolved);
            return Optional.ofNullable(resolved);
        }
    }

    private static Path resolveExecBinaryUncached() {
        String explicit = firstNonBlank(System.getProperty(PROP_NATIVE_EXEC), System.getenv(ENV_NATIVE_EXEC));
        if (explicit != null) {
            Path p = parsePathSafe(explicit);
            return isUsableExecutable(p) ? p : null;
        }
        if (!isSupportedTriple(platformTriple())) {
            return null;
        }
        return findFirstExisting(execBinaryFileName(), true).orElse(null);
    }

    private static Optional<Path> findFirstExisting(String fileName, boolean requireExecutable) {
        for (Path dir : candidateDirectories()) {
            Path candidate = dir.resolve(fileName);
            boolean ok = requireExecutable ? isUsableExecutable(candidate) : Files.isRegularFile(candidate);
            if (ok) {
                return Optional.of(candidate.toAbsolutePath().normalize());
            }
        }
        return extractFromClasspath(platformTriple(), fileName, requireExecutable);
    }

    private static Optional<Path> extractFromClasspath(String triple, String fileName, boolean requireExecutable) {
        String resourcePath = "META-INF/native/" + triple + "/" + fileName;
        ClassLoader loader = PilotNativeLocator.class.getClassLoader();
        if (loader == null) {
            return Optional.empty();
        }
        try (InputStream in = loader.getResourceAsStream(resourcePath)) {
            if (in == null) {
                return Optional.empty();
            }
            return extractFromResource(in, triple, fileName, nativeCacheRoot(), requireExecutable);
        } catch (IOException e) {
            LOG.warn("从 classpath 释放原生资源 {} 失败：{}", resourcePath, e.getMessage());
            return Optional.empty();
        }
    }

    /** 将类路径内嵌的原生二进制按 SHA-256 内容寻址释放到 {@code native-cache/<triple>-<sha256>/}，POSIX 设 0755。 */
    static Optional<Path> extractFromResource(InputStream input, String triple, String fileName, Path cacheRoot,
        boolean requireExecutable) throws IOException {
        if (input == null || cacheRoot == null) {
            return Optional.empty();
        }
        byte[] bytes = input.readAllBytes();
        if (bytes.length == 0) {
            return Optional.empty();
        }
        String digest = Sha256.hex(bytes);
        String dirName = triple + "-" + digest.substring(0, Math.min(16, digest.length()));
        Path targetDir = cacheRoot.resolve(dirName);
        Path targetFile = targetDir.resolve(fileName);
        synchronized (EXTRACT_LOCK) {
            if (Files.isRegularFile(targetFile) && Files.size(targetFile) == bytes.length) {
                ensurePosixExecutable(targetFile);
                boolean ok = requireExecutable ? isUsableExecutable(targetFile) : Files.isRegularFile(targetFile);
                if (ok) {
                    return Optional.of(targetFile.toAbsolutePath().normalize());
                }
            }
            Files.createDirectories(targetDir);
            Path tmp = Files.createTempFile(targetDir, fileName + ".", ".tmp");
            try {
                Files.write(tmp, bytes);
                ensurePosixExecutable(tmp);
                Files.move(tmp, targetFile, StandardCopyOption.REPLACE_EXISTING);
                ensurePosixExecutable(targetFile);
            } finally {
                Files.deleteIfExists(tmp);
            }
        }
        boolean ok = requireExecutable ? isUsableExecutable(targetFile) : Files.isRegularFile(targetFile);
        return ok ? Optional.of(targetFile.toAbsolutePath().normalize()) : Optional.empty();
    }

    private static void ensurePosixExecutable(Path path) {
        if (HostOs.isWindows()) {
            return;
        }
        try {
            if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwxr-xr-x"));
            } else {
                path.toFile().setExecutable(true, false);
            }
        } catch (IOException | UnsupportedOperationException ignored) {
            path.toFile().setExecutable(true, false);
        }
    }

    private static Path nativeCacheRoot() {
        String dataDir = firstNonBlank(System.getProperty("pilot.data.dir"), System.getenv("PILOT_DATA_DIR"));
        if (dataDir != null) {
            Path data = parsePathSafe(dataDir);
            if (data != null) {
                return data.resolve("native-cache");
            }
        }
        return PilotTemp.root().resolve("native-cache");
    }

    private static List<Path> candidateDirectories() {
        List<Path> dirs = new ArrayList<>();
        String triple = platformTriple();

        String explicitDir = firstNonBlank(System.getProperty(PROP_NATIVE_DIR), System.getenv(ENV_NATIVE_DIR));
        if (explicitDir != null) {
            Path base = parsePathSafe(explicitDir);
            if (base != null) {
                dirs.add(base);
                dirs.add(base.resolve(triple));
            }
        }

        Path codeDir = codeSourceDirectory();
        if (codeDir != null) {
            dirs.add(codeDir.resolve("native").resolve(triple));
            dirs.add(codeDir.resolve("native"));
            Path parent = codeDir.getParent();
            if (parent != null) {
                dirs.add(parent.resolve("native").resolve(triple));
                dirs.add(parent.resolve("native"));
            }
            if (isDevBuildClassesDirectory(codeDir)) {
                addDevTargetDirs(dirs, codeDir);
            }
        }

        String dataDir = firstNonBlank(System.getProperty("pilot.data.dir"), System.getenv("PILOT_DATA_DIR"));
        if (dataDir != null) {
            Path data = parsePathSafe(dataDir);
            if (data != null) {
                dirs.add(data.resolve("native").resolve(triple));
                dirs.add(data.resolve("bin"));
            }
        }

        return dirs;
    }

    /**
     * 仅当类路径直接指向本地 Maven 构建目录（{@code target/classes}、{@code target/test-classes}，
     * 或同级存在 {@code pom.xml} 的 {@code target} 目录如 {@code java -jar pilot-server/target/pilot-server-*.jar}）
     * 时才允许探测同源仓库的 {@code pilot-native/target}。
     */
    static boolean isDevBuildClassesDirectory(Path codeDir) {
        if (codeDir == null || !Files.isDirectory(codeDir)) {
            return false;
        }
        Path name = codeDir.getFileName();
        Path parent = codeDir.getParent();
        if (name == null || parent == null) {
            return false;
        }
        String leaf = name.toString();
        if ("target".equals(leaf) && Files.isRegularFile(parent.resolve("pom.xml"))) {
            return true;
        }
        return parent.getFileName() != null && "target".equals(parent.getFileName().toString())
            && ("classes".equals(leaf) || "test-classes".equals(leaf));
    }

    private static void addDevTargetDirs(List<Path> dirs, Path start) {
        Path cursor = start;
        for (int depth = 0; depth < 4 && cursor != null; depth++) {
            Path nativeRoot = cursor.resolve("pilot-native").resolve("target");
            dirs.add(nativeRoot.resolve("release"));
            dirs.add(nativeRoot.resolve("debug"));
            cursor = cursor.getParent();
        }
    }

    private static boolean isUsableExecutable(Path path) {
        if (path == null || !Files.isRegularFile(path)) {
            return false;
        }
        return HostOs.isWindows() || Files.isExecutable(path);
    }

    private static Path codeSourceDirectory() {
        return CodeSourceLocator.resolveArchiveOrClassesDir(PilotNativeLocator.class);
    }

    private static boolean readBooleanFlag(String prop, String env, boolean defaultValue) {
        String val = firstNonBlank(System.getProperty(prop), System.getenv(env));
        if (val == null) {
            return defaultValue;
        }
        return !"false".equalsIgnoreCase(val.strip());
    }

    private static Path parsePathSafe(String raw) {
        try {
            return Path.of(raw).toAbsolutePath().normalize();
        } catch (InvalidPathException ignored) {
            return null;
        }
    }

    private static String nullSafe(String value) {
        return value == null ? "" : value;
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.strip();
        }
        if (b != null && !b.isBlank()) {
            return b.strip();
        }
        return null;
    }
}
