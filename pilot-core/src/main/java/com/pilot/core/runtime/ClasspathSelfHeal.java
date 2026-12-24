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

            // 只有从 classes 目录开发启动时才拍快照；打包成 fat jar 启动时 dirs 为空直接跳过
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

    // 遍历所有 classpath 目录，按目录路径哈希隔离落盘 .class 快照
    static int snapshot(List<Path> classDirs, Path base) {
        int copied = 0;
        for (Path dir : classDirs) {
            copied += snapshotDir(dir, base.resolve(key(dir)));
        }
        return copied;
    }

    private static int snapshotDir(Path dir, Path target) {
        int copied = 0;
        for (Path file : listClassFiles(dir)) {
            if (copySnapshotFile(file, target.resolve(dir.relativize(file).toString()))) copied++;
        }
        return copied;
    }

    private static boolean copySnapshotFile(Path source, Path copy) {
        try {
            Files.createDirectories(copy.getParent());
            Files.copy(source, copy, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException ignored) {
            // 单个文件复制失败不放弃整份快照，尽量保存其余 class
            return false;
        }
    }

    // 逐个 classpath 目录比对快照，只把已被删掉的 .class 补回去，不覆盖新编出来的类
    static int restore(List<Path> classDirs, Path base) {
        int restored = 0;
        for (Path dir : classDirs) {
            restored += restoreDir(dir, base.resolve(key(dir)));
        }
        return restored;
    }

    private static int restoreDir(Path dir, Path copyRoot) {
        if (!Files.isDirectory(copyRoot)) return 0;
        int restored = 0;
        for (Path source : listClassFiles(copyRoot)) {
            if (restoreSingleFile(source, dir.resolve(copyRoot.relativize(source).toString()))) restored++;
        }
        return restored;
    }

    private static List<Path> listClassFiles(Path root) {
        try (Stream<Path> walk = Files.walk(root)) {
            return walk.filter(ClasspathSelfHeal::isClassFile).toList();
        } catch (IOException ignored) {
            // 目录不可读时跳过
            return List.of();
        }
    }

    // 仅当目标路径已不存在时才从快照补回，避免把用户刚编译成功的新版 class 盖回旧版
    private static boolean restoreSingleFile(Path source, Path live) {
        if (Files.exists(live)) return false;
        try {
            Files.createDirectories(live.getParent());
            Files.copy(source, live);
            return true;
        } catch (IOException ignored) {
            // 单个文件恢复失败不中断其余缺口修补
            return false;
        }
    }

    /**
     * 当前 JVM classpath 中的目录项；jar 模式下为空，自愈自动关闭
     */
    static List<Path> classpathDirectories() {
        List<Path> dirs = new ArrayList<>();
        String classpath = System.getProperty("java.class.path", "");
        for (String entry : classpath.split(Pattern.quote(File.pathSeparator))) {
            Path dir = resolveExistingDir(entry);
            if (dir != null && !dirs.contains(dir)) dirs.add(dir);
        }
        return dirs;
    }

    // 把单个 classpath 条目解析为规范化目录路径，jar 文件或非法条目一律跳过
    private static Path resolveExistingDir(String entry) {
        if (entry == null || entry.isBlank()) return null;
        try {
            Path dir = Path.of(entry).toAbsolutePath().normalize();
            return Files.isDirectory(dir) ? dir : null;
        } catch (RuntimeException ignored) {
            // 非法 classpath 条目直接跳过
            return null;
        }
    }

    private static boolean isClassFile(Path file) {
        return file.getFileName().toString().endsWith(".class") && Files.isRegularFile(file);
    }

    private static String key(Path dir) {
        return Sha256.hex(dir.toString()).substring(0, 16);
    }
}
