package com.pilot.core.runtime;

import com.pilot.core.util.PilotTemp;
import com.pilot.core.util.Sha256;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 运行中服务的 class 快照与自愈：启动时把 classpath 目录中的 class 快照到数据目录，
 * 构建失败清空 target/classes 后把缺失的 class 补回，避免运行态服务触发 NoClassDefFoundError
 */
public final class ClasspathSelfHeal {

    private static final String SNAPSHOT_DIR = "runtime-snapshot"; // 快照根目录名
    private static final Object LOCK = new Object(); // 快照初始化互斥锁

    private static Path snapshotRoot; // 已建立快照的落盘目录
    private static int snapshotFiles; // 快照中包含的 class 文件数量
    private static boolean prepared; // 是否已完成首次快照初始化

    private ClasspathSelfHeal() {
    }

    /**
     * 建立（或复用）启动快照；返回记录的 class 文件数，0 表示当前不是从目录启动（jar 模式无需自愈）
     */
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

    /**
     * 把构建删掉的 class 从快照补回；返回恢复的数量
     */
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
                        // 单个文件复制失败不放弃整份快照，尽量保存其余 class
                    }
                }
            } catch (IOException ignored) {
                // 某个 classpath 目录不可读时跳过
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
                        // 单个文件恢复失败不中断其余缺口修补
                    }
                }
            } catch (IOException ignored) {
                // 快照目录不可读时跳过
            }
        }
        return restored;
    }

    /**
     * 当前 JVM classpath 中的目录项；jar 模式下为空，自愈自动关闭
     */
    static List<Path> classpathDirectories() {
        List<Path> dirs = new ArrayList<>();
        String classpath = System.getProperty("java.class.path", "");
        for (String entry : classpath.split(Pattern.quote(File.pathSeparator))) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            try {
                Path dir = Path.of(entry).toAbsolutePath().normalize();
                if (Files.isDirectory(dir) && !dirs.contains(dir)) {
                    dirs.add(dir);
                }
            } catch (RuntimeException ignored) {
                // 非法 classpath 条目直接跳过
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
