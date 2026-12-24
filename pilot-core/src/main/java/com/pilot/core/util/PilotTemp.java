package com.pilot.core.util;

import com.pilot.kit.util.Checks;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

/**
 * Pilot 的私有临时根目录管理
 * <p>
 * 默认落在数据目录下的 tmp/（数据目录本身默认为工作区下的 .pilot），不再往系统 %TEMP% / /tmp 写副产物；
 * 需要换位置时可通过系统属性 pilot.temp.dir 或环境变量 PILOT_TEMP_DIR 覆盖。
 */
public final class PilotTemp {

    public static final String PROPERTY = "pilot.temp.dir"; // 临时根目录覆盖系统属性名
    public static final String ENV = "PILOT_TEMP_DIR"; // 临时根目录覆盖环境变量名

    private static final List<String> CLEANED_PREFIXES = List.of("sandbox-", "smoke-"); // 启动清理仅限这些前缀目录

    private PilotTemp() {
    }

    /**
     * 数据目录：pilot.data.dir / PILOT_DATA_DIR 优先，否则取当前目录下的 .pilot
     */
    public static Path dataDir() {
        String configured = System.getProperty("pilot.data.dir", "");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("PILOT_DATA_DIR");
        }
        Path root = configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.dir", "."), ".pilot")
                : Path.of(configured);
        return root.toAbsolutePath().normalize();
    }

    /**
     * 临时根目录；每次调用均确保目录存在，创建失败时交由调用方处理而不阻塞启动
     */
    public static Path root() {
        String configured = System.getProperty(PROPERTY, "");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv(ENV);
        }
        Path root = configured == null || configured.isBlank() ? dataDir().resolve("tmp") : Path.of(configured);
        root = root.toAbsolutePath().normalize();
        try {
            Files.createDirectories(root);
        } catch (IOException ignored) {
            // 创建失败时由调用方按自己的错误路径处理，这里不把启动挡住
        }
        return root;
    }

    /**
     * 获取临时根下的分类目录（如 sandbox-123、jdtls/abc），越界路径直接拒绝
     */
    public static Path directory(String bucket) {
        Path root = root();
        Path dir = root.resolve(bucket).normalize();
        Checks.isTrue(dir.startsWith(root), "临时目录越界: " + bucket);
        try {
            return Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("无法创建临时目录: " + dir, e);
        }
    }

    /**
     * 清理早于 age 的沙箱与冒烟目录，遇占用跳过，返回实际删掉的目录数
     */
    public static int cleanupOlderThan(Duration age) {
        Path root = root();
        Instant cutoff = Instant.now().minus(age);
        int removed = 0;

        // 先一次性列完目录并关闭 DirectoryStream，避免一边遍历一边删除在 Windows 上锁句柄
        List<Path> entries;
        try (Stream<Path> list = Files.list(root)) {
            entries = list.toList();
        } catch (IOException e) {
            return 0;
        }

        // 只清理白名单前缀（sandbox-/smoke-）的过期子目录，不动 jdtls 等长期缓存目录
        for (Path entry : entries) {
            String name = entry.getFileName().toString();
            if (CLEANED_PREFIXES.stream().noneMatch(name::startsWith) || !Files.isDirectory(entry)) continue;
            if (deleteIfOlderThan(entry, cutoff)) removed++;
        }
        return removed;
    }

    /**
     * 修改时间早于 cutoff 时尽力删除该目录；文件正被占用时静默跳过等下次再清
     */
    private static boolean deleteIfOlderThan(Path entry, Instant cutoff) {
        try {
            if (!Files.getLastModifiedTime(entry).toInstant().isBefore(cutoff)) return false;
            FileTrees.deleteBestEffort(entry);
            return true;
        } catch (IOException ignored) {
            // 正被别的命令占用：跳过，下次启动再清
            return false;
        }
    }
}
