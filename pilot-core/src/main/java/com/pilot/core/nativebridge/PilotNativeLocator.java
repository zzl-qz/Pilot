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

    // 汇总会影响 pilot-exec 路径解析的系统属性和环境变量，拼成缓存指纹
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
        if (!isExecEnabled()) return Optional.empty();
        String key = execConfigKey();
        Optional<Path> hit = resolveCachedExec(cachedExec, key);
        if (hit != null) return hit;
        synchronized (EXEC_CACHE_LOCK) {
            Optional<Path> lockedHit = resolveCachedExec(cachedExec, key);
            if (lockedHit != null) return lockedHit;
            Path resolved = resolveExecBinaryUncached();
            cachedExec = new ExecCache(key, resolved);
            return Optional.ofNullable(resolved);
        }
    }

    // 命中配置指纹时复查可执行文件是否还在磁盘上（防缓存目录被外部清理后返回失效路径）
    private static Optional<Path> resolveCachedExec(ExecCache cache, String key) {
        if (cache == null || !key.equals(cache.getConfigKey())) return null;
        if (cache.getPath() == null) return Optional.empty();
        return isUsableExecutable(cache.getPath()) ? Optional.of(cache.getPath()) : null;
    }

    // 实际查找 pilot-exec：显式指定路径优先，否则按可信目录和内嵌 classpath 资源依次找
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

    // 先扫磁盘上的可信候选目录，都找不到再从 fat JAR 的 META-INF/native 里释放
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

    // 从 JAR 包 META-INF/native/<triple>/<fileName> 读取内嵌产物并释放到本地缓存目录
    private static Optional<Path> extractFromClasspath(String triple, String fileName, boolean requireExecutable) {
        String resourcePath = "META-INF/native/" + triple + "/" + fileName;
        ClassLoader loader = PilotNativeLocator.class.getClassLoader();
        if (loader == null) {
            return Optional.empty();
        }

        // 资源存在时按内容哈希落盘到 native-cache，IO 异常只打告警并回退纯 Java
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

        // 先全量读入算内容哈希，不同版本的二进制落到不同子目录，天然隔离避免覆盖正在运行的进程文件
        byte[] bytes = input.readAllBytes();
        if (bytes.length == 0) {
            return Optional.empty();
        }
        String digest = Sha256.hex(bytes);
        String dirName = triple + "-" + digest.substring(0, Math.min(16, digest.length()));
        Path targetDir = cacheRoot.resolve(dirName);
        Path targetFile = targetDir.resolve(fileName);

        // 持锁写临时文件 -> 赋可执行权限 -> 原子 rename，防止并发线程读到写一半的半截二进制
        synchronized (EXTRACT_LOCK) {
            if (isCachedTargetReady(targetFile, bytes.length, requireExecutable)) {
                return Optional.of(targetFile.toAbsolutePath().normalize());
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

    // 检查已释放缓存文件大小与可执行位是否完整，避免重复写盘
    private static boolean isCachedTargetReady(Path targetFile, int expectedSize, boolean requireExecutable)
            throws IOException {
        if (!Files.isRegularFile(targetFile) || Files.size(targetFile) != expectedSize) return false;
        ensurePosixExecutable(targetFile);
        return requireExecutable ? isUsableExecutable(targetFile) : Files.isRegularFile(targetFile);
    }

    // 在 macOS/Linux 上把释放出来的原生文件设为 0755，Windows 无需处理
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
        Path data = parseConfiguredPath("pilot.data.dir", "PILOT_DATA_DIR");
        return (data != null ? data : PilotTemp.root()).resolve("native-cache");
    }

    // 按优先级拼装可信搜索目录：显式指定目录 > 安装目录/开发态构建目录 > 数据目录
    private static List<Path> candidateDirectories() {
        List<Path> dirs = new ArrayList<>();
        String triple = platformTriple();
        addExplicitNativeDirs(dirs, triple);
        addCodeSourceDirs(dirs, triple);
        addDataDirs(dirs, triple);
        return dirs;
    }

    // 追加 pilot.native.dir / PILOT_NATIVE_DIR 显式配置的目录
    private static void addExplicitNativeDirs(List<Path> dirs, String triple) {
        Path base = parseConfiguredPath(PROP_NATIVE_DIR, ENV_NATIVE_DIR);
        if (base == null) return;
        dirs.add(base);
        dirs.add(base.resolve(triple));
    }

    // 追加安装包旁边的 native/ 目录；本地 Maven 开发态顺带探测同源仓库的 pilot-native/target
    private static void addCodeSourceDirs(List<Path> dirs, String triple) {
        Path codeDir = codeSourceDirectory();
        if (codeDir == null) return;
        dirs.add(codeDir.resolve("native").resolve(triple));
        dirs.add(codeDir.resolve("native"));
        Path parent = codeDir.getParent();
        if (parent != null) {
            dirs.add(parent.resolve("native").resolve(triple));
            dirs.add(parent.resolve("native"));
        }
        if (isDevBuildClassesDirectory(codeDir)) addDevTargetDirs(dirs, codeDir);
    }

    // 追加 PILOT_DATA_DIR 下的 native/<triple> 和 bin 目录
    private static void addDataDirs(List<Path> dirs, String triple) {
        Path data = parseConfiguredPath("pilot.data.dir", "PILOT_DATA_DIR");
        if (data == null) return;
        dirs.add(data.resolve("native").resolve(triple));
        dirs.add(data.resolve("bin"));
    }

    private static Path parseConfiguredPath(String prop, String env) {
        String raw = Copies.firstNonBlank(System.getProperty(prop), System.getenv(env));
        return raw.isEmpty() ? null : parsePathSafe(raw);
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

        // 只放行 Maven 构建产出目录（target/classes、target/test-classes 或旁边有 pom.xml 的 target），防误扫普通安装路径
        String leaf = name.toString();
        if ("target".equals(leaf) && Files.isRegularFile(parent.resolve("pom.xml"))) {
            return true;
        }
        return parent.getFileName() != null && "target".equals(parent.getFileName().toString())
                && ("classes".equals(leaf) || "test-classes".equals(leaf));
    }

    // 从开发态 classes 目录向上最多找 4 层，追加同仓 pilot-native/target/{release,debug}
    private static void addDevTargetDirs(List<Path> dirs, Path start) {
        Path cursor = start;
        for (int depth = 0; depth < 4 && cursor != null; depth++) {
            Path nativeRoot = cursor.resolve("pilot-native").resolve("target");
            dirs.add(nativeRoot.resolve("release"));
            dirs.add(nativeRoot.resolve("debug"));
            cursor = cursor.getParent();
        }
    }

    // 判断目标文件是否为可执行文件（Windows 不检查 POSIX 可执行位）
    private static boolean isUsableExecutable(Path path) {
        if (path == null || !Files.isRegularFile(path)) {
            return false;
        }
        return HostOs.isWindows() || Files.isExecutable(path);
    }

    private static Path codeSourceDirectory() {
        return CodeSourceLocator.resolveArchiveOrClassesDir(PilotNativeLocator.class);
    }

    // 读开关配置：系统属性优先于环境变量，只有明确写 "false" 才关闭
    private static boolean readBooleanFlag(String prop, String env, boolean defaultValue) {
        String val = Copies.firstNonBlank(System.getProperty(prop), System.getenv(env));
        if (val.isEmpty()) {
            return defaultValue;
        }
        return !"false".equalsIgnoreCase(val);
    }

    // 安全解析路径字符串，遇到非法字符返回 null 而不抛异常中断启动
    private static Path parsePathSafe(String raw) {
        try {
            return Path.of(raw).toAbsolutePath().normalize();
        } catch (InvalidPathException ignored) {
            return null;
        }
    }
}
