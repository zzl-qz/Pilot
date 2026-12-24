package com.pilot.core.tool.command;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.stream.Stream;

import lombok.EqualsAndHashCode;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

/**
 * 轻量跨平台文件状态追踪器（用于 Headless CLI 与隔离环境，防止 run_command 改文件逃逸验证门禁）
 */
@Slf4j
class FileStatChangeTracker implements CommandChangeTracker {

    private static final int MAX_DEPTH = 10; // 工作区目录遍历最大深度
    private static final Set<String> IGNORED = Set.of(".git", "node_modules", "target", "build", "dist", "out",
        ".gradle", ".idea", ".venv", "venv", "__pycache__", ".pilot"); // 忽略的构建产物与依赖目录

    private final ConcurrentMap<String, WorkspaceSnapshot> snapshots = new ConcurrentHashMap<>(); // 命令前文件基线表

    @Getter
    @EqualsAndHashCode
    private static class FileEntry {
        private final long size; // 文件字节数
        private final long modifiedMillis; // 最后修改时间戳（毫秒）

        FileEntry(long size, long modifiedMillis) {
            this.size = size;
            this.modifiedMillis = modifiedMillis;
        }
    }

    @Getter
    private static class WorkspaceSnapshot {
        private final Path root; // 规范化的工作区根目录
        private final Map<String, FileEntry> files; // 相对路径到文件状态映射

        WorkspaceSnapshot(Path root, Map<String, FileEntry> files) {
            this.root = root;
            this.files = files;
        }
    }

    // 命令开始前拍一份工作区文件大小与修改时间基线快照，供结束后比对
    @Override
    public Handle begin(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return Handle.none();
        }
        Path root = workspace.toAbsolutePath().normalize();
        String id = UUID.randomUUID().toString();
        snapshots.put(id, new WorkspaceSnapshot(root, scan(root)));
        return new Handle("stat", id);
    }

    // 取出命令前基线并与当前工作区重新扫描结果比对，找出新增、修改和被删除的文件路径
    @Override
    public Result finish(Handle handle) {
        if (handle == null || !handle.active()) {
            return Result.empty();
        }
        WorkspaceSnapshot before = snapshots.remove(handle.id());
        if (before == null) {
            return Result.empty();
        }

        // 先比对现存文件里新增或 size/mtime 变化的，再补上命令前存在但现已删除的文件
        Map<String, FileEntry> after = scan(before.getRoot());
        ArrayList<String> changed = new ArrayList<>();
        after.forEach((path, entry) -> {
            if (!entry.equals(before.getFiles().get(path))) {
                changed.add(path);
            }
        });
        before.getFiles().keySet().forEach(path -> {
            if (!after.containsKey(path)) {
                changed.add(path);
            }
        });
        return new Result(changed, true, "");
    }

    // 深度上限 10 层遍历工作区普通文件，构建相对路径到 (size, mtime) 的快照表
    private static Map<String, FileEntry> scan(Path root) {
        Map<String, FileEntry> map = new HashMap<>();
        try (Stream<Path> walk = Files.walk(root, MAX_DEPTH)) {
            walk.filter(Files::isRegularFile).forEach(file -> recordFile(root, file, map));
        } catch (IOException e) {
            log.debug("扫描工作区文件变更失败: {}", e.getMessage());
        }
        return map;
    }

    // 记录单个文件元数据，自动跳过位于 .git/node_modules/target 等构建依赖目录下的产物
    private static void recordFile(Path root, Path file, Map<String, FileEntry> map) {
        Path rel = root.relativize(file);
        for (int i = 0; i < rel.getNameCount() - 1; i++) {
            if (IGNORED.contains(rel.getName(i).toString())) {
                return;
            }
        }
        try {
            map.put(rel.toString().replace('\\', '/'),
                new FileEntry(Files.size(file), Files.getLastModifiedTime(file).toMillis()));
        } catch (IOException e) {
            log.trace("跳过不可读文件 {}: {}", file, e.getMessage());
        }
    }
}
