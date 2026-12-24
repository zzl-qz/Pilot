package com.pilot.core.exec;

import com.pilot.core.util.Sha256;
import com.pilot.kit.util.Checks;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;

/**
 * 项目专用依赖缓存：按工作区、容器镜像与依赖清单哈希分区并加独占文件锁。
 * 锁文件留在宿主机不进入容器，确保容器构建只能修改自身缓存目录。
 */
public class DependencyCache implements AutoCloseable {

    private static final long MAX_MANIFEST_BYTES = 32L * 1024 * 1024; // 单个依赖清单允许参与哈希的最大体积，防超大文件拖垮内存
    private static final Set<String> MANIFEST_NAMES = Set.of("pom.xml", "package.json", "package-lock.json",
            "npm-shrinkwrap.json", "pnpm-lock.yaml", "yarn.lock", "build.gradle", "build.gradle.kts",
            "gradle.lockfile", "gradle-wrapper.properties", "maven-wrapper.properties"); // 决定依赖缓存分区键的清单文件名

    private final Path path; // 可挂载进容器的缓存内容目录
    private final FileChannel channel; // 缓存独占锁对应的文件通道
    private final FileLock lock; // 缓存目录独占锁句柄

    private DependencyCache(Path path, FileChannel channel, FileLock lock) {
        this.path = path;
        this.channel = channel;
        this.lock = lock;
    }

    public Path path() {
        return path;
    }

    /**
     * 为当前工作区与构建镜像获取并锁定独立依赖缓存目录；未启用缓存根时返回空句柄。
     */
    public static DependencyCache acquire(Path cacheRoot, Path workspace, String image, Path snapshot)
            throws IOException {
        if (cacheRoot == null) {
            return new DependencyCache(null, null, null);
        }
        Files.createDirectories(cacheRoot);
        Path root = cacheRoot.toRealPath();

        // 1. 按工作区、镜像与稳定排序的依赖清单哈希计算分区目录
        StringBuilder key = new StringBuilder(workspace.toRealPath().toString()).append('\n').append(image);
        try (var files = Files.walk(snapshot)) {
            for (Path file : files.filter(Files::isRegularFile).filter(DependencyCache::isManifest).sorted().toList()) {
                Checks.isTrue(!Files.isSymbolicLink(file) && Files.size(file) <= MAX_MANIFEST_BYTES,
                        () -> new IOException("依赖清单无效"));
                key.append('\n')
                        .append(snapshot.relativize(file).toString().replace('\\', '/'))
                        .append(':')
                        .append(Sha256.hex(Files.readString(file)));
            }
        }
        Path folder = root.resolve(Sha256.hex(key.toString()));
        Checks.isTrue(!Files.isSymbolicLink(folder), () -> new IOException("依赖缓存目录不能是链接"));
        Files.createDirectories(folder);

        // 2. 获取独占文件锁并校验缓存内容目录不与工作副本重叠
        Path lockFile = folder.resolve("cache.lock");
        Path content = folder.resolve("content");
        Checks.isTrue(!Files.isSymbolicLink(lockFile) && !Files.isSymbolicLink(content),
                () -> new IOException("依赖缓存包含链接入口"));
        FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        FileLock lock = null;
        try {
            try {
                lock = channel.tryLock();
            } catch (OverlappingFileLockException ignored) {
                // 同 JVM 并发抢锁时视为被占用，交给下方统一报错
            }
            Checks.isNotNull(lock, () -> new IOException("本项目依赖缓存正在被其他校验使用，请稍后重试"));
            Files.createDirectories(content);
            validateMount(content, snapshot.toRealPath());
            return new DependencyCache(content.toRealPath(), channel, lock);
        } catch (IOException | RuntimeException e) {
            if (lock != null) {
                lock.release();
            }
            channel.close();
            throw e;
        }
    }

    /** 校验待挂载的缓存目录不是符号链接，且和工作副本彼此完全隔离不重叠 */
    static void validateMount(Path path, Path workspace) throws IOException {
        Path normalized = path.toAbsolutePath().normalize();
        // 系统临时目录的 /var -> /private/var 是合法祖先别名，但入口目录自身不能是符号链接
        Checks.isTrue(!Files.isSymbolicLink(normalized) && Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS),
                () -> new IOException("依赖缓存不是独立目录"));
        Path real = normalized.toRealPath();
        Path work = workspace.toRealPath();
        Checks.isTrue(!real.startsWith(work) && !work.startsWith(real), () -> new IOException("依赖缓存不能与工作副本重叠"));
    }

    /** 释放缓存目录独占锁并关闭底层文件通道 */
    @Override
    public void close() throws IOException {
        try {
            if (lock != null) {
                lock.release();
            }
        } finally {
            if (channel != null) {
                channel.close();
            }
        }
    }

    private static boolean isManifest(Path path) {
        return MANIFEST_NAMES.contains(path.getFileName().toString());
    }
}
