package com.pilot.core.nativebridge;

import com.pilot.core.util.HostOs;
import com.pilot.core.util.PilotTemp;
import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Copies;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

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

/**
 * 跨平台原生动态库（pilot_core_native）与原生执行器（pilot-exec）路径发现
 * <p>
 * 仅从可信位置发现原生产物：显式系统属性/环境变量、Pilot 自身安装目录（codeSource 旁 native/&lt;os&gt;-&lt;arch&gt;/）、
 * 数据目录（PILOT_DATA_DIR/native/&lt;os&gt;-&lt;arch&gt;/），以及本地 Maven 开发态 target/classes 对应的同源仓库构建目录；
 * 绝不扫描不受信任的当前工作目录 user.dir，防范 CWE-426 恶意库劫持。
 */
@Slf4j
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

    private static final Object EXEC_CACHE_LOCK = new Object(); // 执行器路径发现缓存锁
    private static final Object EXTRACT_LOCK = new Object(); // 类路径资源释放互斥锁

    private static volatile ExecCache cachedExec; // 按配置指纹缓存的 pilot-exec 路径

    @Getter
    private static class ExecCache {
        private final String configKey; // 影响路径解析的系统属性与环境变量指纹
        private final Path path; // 已解析的执行器路径（未找到时为 null）

        private ExecCache(String configKey, Path path) {
            this.configKey = configKey;
            this.path = path;
        }
    }

    private PilotNativeLocator() {
    }

    /**
     * 重置可执行文件发现缓存（仅供测试在切换系统属性或临时路径时调用）
     */
    public static void resetForTests() {
        synchronized (EXEC_CACHE_LOCK) {
            cachedExec = null;
        }
    }

    /**
     * 总开关：默认开启，显式设为 false 时强制走 Java 回退路径（便于单测与排障）
     */
    public static boolean isNativeEnabled() {
        return readBooleanFlag(PROP_NATIVE_ENABLED, ENV_NATIVE_ENABLED, true);
    }

    /**
     * pilot-exec 执行器开关：默认随总开关开启，也可单独关闭
     */
    public static boolean isExecEnabled() {
        return isNativeEnabled() && readBooleanFlag(PROP_EXEC_ENABLED, ENV_EXEC_ENABLED, true);
    }

    /**
     * 当前平台的动态库标准文件名
     */
    public static String sharedLibraryFileName() {
        if (HostOs.isWindows()) {
            return "pilot_core_native.dll";
        }
        if (HostOs.isMac()) {
            return "libpilot_core_native.dylib";
        }
        return "libpilot_core_native.so";
    }

    /**
     * 当前平台的 pilot-exec 可执行文件名
     */
    public static String execBinaryFileName() {
        return HostOs.isWindows() ? "pilot-exec.exe" : "pilot-exec";
    }

    /**
     * 规范化平台架构标识（例如 darwin-arm64、linux-x64、win32-x64）；未受支持架构明确标为 unsupported
     */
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

    /**
     * 返回影响动态库路径解析的配置指纹（纯内存读取，供 PilotNativeLibrary 避免热路径重复磁盘 stat）
     */
    static String libraryConfigKey() {
        return Copies.firstNonBlank(System.getProperty(PROP_NATIVE_LIB), System.getenv(ENV_NATIVE_LIB)) + "\0"
                + Copies.firstNonBlank(System.getProperty(PROP_NATIVE_DIR), System.getenv(ENV_NATIVE_DIR)) + "\0"
                + Copies.firstNonBlank(System.getProperty("pilot.data.dir"), System.getenv("PILOT_DATA_DIR"));
    }

    private static String execConfigKey() {
        return Copies.firstNonBlank(System.getProperty(PROP_NATIVE_EXEC), System.getenv(ENV_NATIVE_EXEC)) + "\0"
                + Copies.firstNonBlank(System.getProperty(PROP_NATIVE_DIR), System.getenv(ENV_NATIVE_DIR)) + "\0"
                + Copies.firstNonBlank(System.getProperty("pilot.data.dir"), System.getenv("PILOT_DATA_DIR"));
    }

    /**
     * 发现本机 pilot_core_native 动态库；未启用或不存在时返回空
     */
    public static Optional<Path> findSharedLibrary() {
        if (!isNativeEnabled()) {
            return Optional.empty();
        }
        String explicit = Copies.firstNonBlank(System.getProperty(PROP_NATIVE_LIB), System.getenv(ENV_NATIVE_LIB));
        if (!explicit.isEmpty()) {
            Path path = parsePathSafe(explicit);
            return path != null && Files.isRegularFile(path) ? Optional.of(path) : Optional.empty();
        }
        if (!isSupportedTriple(platformTriple())) {
            return Optional.empty();
        }
        return findFirstExisting(sharedLibraryFileName(), false);
    }

    /**
     * 发现本机 pilot-exec 可执行文件（按配置缓存命中路径并在返回前校验文件仍可执行）；未启用或不存在时返回空
     */
    public static Optional<Path> findExecBinary() {
        if (!isExecEnabled()) {
            return Optional.empty();
        }
        String key = execConfigKey();
        ExecCache cached = cachedExec;
        if (cached != null && key.equals(cached.getConfigKey())) {
            if (cached.getPath() == null) {
                return Optional.empty();
            }
            if (isUsableExecutable(cached.getPath())) {
                return Optional.of(cached.getPath());
            }
        }
        synchronized (EXEC_CACHE_LOCK) {
            ExecCache current = cachedExec;
            if (current != null && key.equals(current.getConfigKey())) {
                if (current.getPath() == null) {
                    return Optional.empty();
                }
                if (isUsableExecutable(current.getPath())) {
                    return Optional.of(current.getPath());
                }
            }
            Path resolved = resolveExecBinaryUncached();
            cachedExec = new ExecCache(key, resolved);
            return Optional.ofNullable(resolved);
        }
    }

    private static Path resolveExecBinaryUncached() {
        String explicit = Copies.firstNonBlank(System.getProperty(PROP_NATIVE_EXEC), System.getenv(ENV_NATIVE_EXEC));
        if (!explicit.isEmpty()) {
            Path path = parsePathSafe(explicit);
            return isUsableExecutable(path) ? path : null;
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
            log.warn("从 classpath 释放原生资源 {} 失败：{}", resourcePath, e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 将类路径内嵌的原生二进制按 SHA-256 内容寻址释放到 native-cache/&lt;triple&gt;-&lt;sha256&gt;/，POSIX 设 0755
     */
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
        String dataDir = Copies.firstNonBlank(System.getProperty("pilot.data.dir"), System.getenv("PILOT_DATA_DIR"));
        if (!dataDir.isEmpty()) {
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

        // 1. 显式指定的原生目录优先级最高
        String explicitDir = Copies.firstNonBlank(System.getProperty(PROP_NATIVE_DIR), System.getenv(ENV_NATIVE_DIR));
        if (!explicitDir.isEmpty()) {
            Path base = parsePathSafe(explicitDir);
            if (base != null) {
                dirs.add(base);
                dirs.add(base.resolve(triple));
            }
        }

        // 2. 安装包或开发构建所在代码源目录及其同源仓库 target 目录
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

        // 3. 数据目录下的原生缓存与 bin 目录
        String dataDir = Copies.firstNonBlank(System.getProperty("pilot.data.dir"), System.getenv("PILOT_DATA_DIR"));
        if (!dataDir.isEmpty()) {
            Path data = parsePathSafe(dataDir);
            if (data != null) {
                dirs.add(data.resolve("native").resolve(triple));
                dirs.add(data.resolve("bin"));
            }
        }
        return dirs;
    }

    /**
     * 仅当类路径直接指向本地 Maven 构建目录（target/classes、target/test-classes，
     * 或同级存在 pom.xml 的 target 目录如 java -jar pilot-server/target/pilot-server-*.jar）
     * 时才允许探测同源仓库的 pilot-native/target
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
        String val = Copies.firstNonBlank(System.getProperty(prop), System.getenv(env));
        if (val.isEmpty()) {
            return defaultValue;
        }
        return !"false".equalsIgnoreCase(val);
    }

    private static Path parsePathSafe(String raw) {
        try {
            return Path.of(raw).toAbsolutePath().normalize();
        } catch (InvalidPathException ignored) {
            return null;
        }
    }
}
