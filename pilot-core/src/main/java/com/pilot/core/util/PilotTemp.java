package com.pilot.core.util;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

/**
 * Pilot 的私有临时根目录。
 *
 * <p>默认是数据目录下的 {@code tmp/}（数据目录本身默认是工作区下的 {@code .pilot}），不再往系统
 * {@code %TEMP%} / {@code /tmp} 写副产物；需要换位置时设 {@code pilot.temp.dir} 或环境变量
 * {@code PILOT_TEMP_DIR}。沙箱的私有临时目录、LSP 数据、冒烟目录都在这个根下面。
 */
public final class PilotTemp {
    public static final String PROPERTY = "pilot.temp.dir";
    public static final String ENV = "PILOT_TEMP_DIR";
    /** 启动清理只删这些前缀的目录，绝不碰数据目录里其它内容。 */
    private static final List<String> CLEANED_PREFIXES = List.of("sandbox-", "smoke-");

    private PilotTemp() {
    }

    /** 数据目录：{@code pilot.data.dir} / {@code PILOT_DATA_DIR} 优先，否则当前目录下的 {@code .pilot}。 */
    public static Path dataDir() {
        String configured = System.getProperty("pilot.data.dir", "");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("PILOT_DATA_DIR");
        }
        Path root = configured == null || configured.isBlank() ? Path.of(System.getProperty("user.dir", "."), ".pilot")
            : Path.of(configured);
        return root.toAbsolutePath().normalize();
    }

    /** 临时根目录；每次调用都确保目录存在，失败时退回数据目录下的 {@code tmp}。 */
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
            // 创建失败时由调用方按自己的错误路径处理，这里不把启动挡住。
        }
        return root;
    }

    /** 临时根下的某个分类目录（如 {@code sandbox-123}、{@code jdtls/abc}），越界路径直接拒绝。 */
    public static Path directory(String bucket) {
        Path root = root();
        Path dir = root.resolve(bucket).normalize();
        if (!dir.startsWith(root)) {
            throw new IllegalArgumentException("临时目录越界: " + bucket);
        }
        try {
            return Files.createDirectories(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("无法创建临时目录: " + dir, e);
        }
    }

    /**
     * 删掉早于 {@code age} 的沙箱/冒烟目录；删不掉就跳过。
     *
     * <p>以前落在系统临时目录时有磁盘清理兜底，现在落在数据目录下，必须自己回收，否则每条命令一个
     * {@code sandbox-*} 目录会一直堆着。
     *
     * @return 实际删掉的目录数
     */
    public static int cleanupOlderThan(Duration age) {
        Path root = root();
        Instant cutoff = Instant.now().minus(age);
        int removed = 0;
        List<Path> entries;
        try (Stream<Path> list = Files.list(root)) {
            entries = list.toList();
        } catch (IOException e) {
            return 0;
        }
        for (Path entry : entries) {
            String name = entry.getFileName().toString();
            if (CLEANED_PREFIXES.stream().noneMatch(name::startsWith) || !Files.isDirectory(entry)) {
                continue;
            }
            try {
                if (Files.getLastModifiedTime(entry).toInstant().isBefore(cutoff)) {
                    FileTrees.deleteBestEffort(entry);
                    removed++;
                }
            } catch (IOException ignored) {
                // 正被别的命令占用：跳过，下次启动再清。
            }
        }
        return removed;
    }
}
