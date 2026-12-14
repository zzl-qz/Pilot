package com.pilot.core.runtime;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import com.pilot.core.util.PilotTemp;
import com.pilot.core.util.Sha256;

/**
 * 运行中服务的 class 快照与自愈。
 *
 * <p>源码态启动时 JVM 从 {@code target/classes} 加载类，agent 又在同一目录构建；Maven 增量编译失败会先删掉
 * 模块上一批 class 再退出，于是运行中的服务随手加载下一个类就 {@code NoClassDefFoundError}（本仓库踩过三次）。
 *
 * <p>DSH 这类产品的做法是运行时来自不可变发布物（{@code app.asar}），构建怎么折腾都碰不到进程。我们没有换
 * 启动形态之前，用等价的一层：启动时把当前 classpath 目录里的 class 文件快照到数据目录，构建命令结束后把
 * 缺失的 class 补回去——服务不用重启，调用方也看不到缺类。
 */
public final class ClasspathSelfHeal {
    private static final String SNAPSHOT_DIR = "runtime-snapshot";
    private static final Object LOCK = new Object();

    private static Path snapshotRoot;
    private static int snapshotFiles;
    private static boolean prepared;

    private ClasspathSelfHeal() {
    }

    /** 建立（或复用）启动快照；返回记录的 class 文件数，0 表示当前不是从目录启动（jar 模式无需自愈）。 */
    public static int ensureSnapshot() {
        synchronized (LOCK) {
            if (prepared) {
                return snapshotFiles;
            }
            prepared = true;
            List<Path> dirs = classpathDirectories();
            if (dirs.isEmpty()) {
                return 0;
            }
            Path base = PilotTemp.dataDir().resolve(SNAPSHOT_DIR);
            snapshotFiles = snapshot(dirs, base);
            snapshotRoot = snapshotFiles > 0 ? base : null;
            return snapshotFiles;
        }
    }

    /** 把构建删掉的 class 从快照补回；返回恢复的数量。 */
    public static int restoreMissing() {
        ensureSnapshot();
        Path base = snapshotRoot;
        if (base == null) {
            return 0;
        }
        return restore(classpathDirectories(), base);
    }

    static int snapshot(List<Path> classDirs, Path base) {
        int copied = 0;
        for (Path dir : classDirs) {
            Path target = base.resolve(key(dir));
            try (Stream<Path> walk = Files.walk(dir)) {
                for (Path file : walk.filter(ClasspathSelfHeal::isClassFile).toList()) {
                    Path copy = target.resolve(dir.relativize(file).toString());
                    try {
                        Files.createDirectories(copy.getParent());
                        Files.copy(file, copy, StandardCopyOption.REPLACE_EXISTING);
                        copied++;
                    } catch (IOException ignored) {
                        // 单个文件复制失败不放弃整份快照：能救多少救多少。
                    }
                }
            } catch (IOException ignored) {
                // 某个 classpath 目录读不了就跳过。
            }
        }
        return copied;
    }

    static int restore(List<Path> classDirs, Path base) {
        int restored = 0;
        for (Path dir : classDirs) {
            Path copyRoot = base.resolve(key(dir));
            if (!Files.isDirectory(copyRoot)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(copyRoot)) {
                for (Path source : walk.filter(ClasspathSelfHeal::isClassFile).toList()) {
                    Path live = dir.resolve(copyRoot.relativize(source).toString());
                    if (Files.exists(live)) {
                        continue;
                    }
                    try {
                        Files.createDirectories(live.getParent());
                        Files.copy(source, live);
                        restored++;
                    } catch (IOException ignored) {
                        // 补不回来的文件留到下次；不能因为一个文件失败就中断。
                    }
                }
            } catch (IOException ignored) {
                // 快照目录读不了就跳过。
            }
        }
        return restored;
    }

    /** 当前 JVM classpath 里的目录项；jar 模式下为空，自愈自动关闭。 */
    static List<Path> classpathDirectories() {
        List<Path> dirs = new ArrayList<>();
        String classpath = System.getProperty("java.class.path", "");
        for (String entry : classpath.split(File.pathSeparator)) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            try {
                Path dir = Path.of(entry).toAbsolutePath().normalize();
                if (Files.isDirectory(dir) && !dirs.contains(dir)) {
                    dirs.add(dir);
                }
            } catch (RuntimeException ignored) {
                // 非法 classpath 条目直接跳过。
            }
        }
        return dirs;
    }

    private static boolean isClassFile(Path file) {
        return file.getFileName().toString().endsWith(".class") && Files.isRegularFile(file);
    }

    private static String key(Path dir) {
        return Sha256.hex(dir.toString()).substring(0, 16);
    }
}
