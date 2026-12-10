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

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 轻量跨平台文件状态追踪器（用于 Headless CLI 与隔离环境，防止 run_command 改文件逃逸验证门禁）。 */
final class FileStatChangeTracker implements CommandChangeTracker {
    private static final Logger LOG = LoggerFactory.getLogger(FileStatChangeTracker.class);
    private static final int MAX_DEPTH = 10;
    private static final Set<String> IGNORED = Set.of(".git", "node_modules", "target", "build", "dist", "out",
        ".gradle", ".idea", ".venv", "venv", "__pycache__", ".pilot");
    private final ConcurrentMap<String, Snapshot> snapshots = new ConcurrentHashMap<>();

    private record Entry(long size, long modifiedMillis) {
    }

    private record Snapshot(Path root, Map<String, Entry> files) {
    }

    @Override
    public Handle begin(Path workspace) {
        if (workspace == null || !Files.isDirectory(workspace)) {
            return Handle.none();
        }
        Path root = workspace.toAbsolutePath().normalize();
        String id = UUID.randomUUID().toString();
        snapshots.put(id, new Snapshot(root, scan(root)));
        return new Handle("stat", id);
    }

    @Override
    public Result finish(Handle handle) {
        if (handle == null || !handle.active()) {
            return Result.empty();
        }
        Snapshot before = snapshots.remove(handle.id());
        if (before == null) {
            return Result.empty();
        }
        Map<String, Entry> after = scan(before.root());
        ArrayList<String> changed = new ArrayList<>();
        after.forEach((path, entry) -> {
            if (!entry.equals(before.files().get(path))) {
                changed.add(path);
            }
        });
        before.files().keySet().forEach(path -> {
            if (!after.containsKey(path)) {
                changed.add(path);
            }
        });
        return new Result(changed, true, "");
    }

    private static Map<String, Entry> scan(Path root) {
        Map<String, Entry> map = new HashMap<>();
        try (Stream<Path> walk = Files.walk(root, MAX_DEPTH)) {
            walk.filter(Files::isRegularFile).forEach(file -> recordFile(root, file, map));
        } catch (IOException e) {
            LOG.debug("扫描工作区文件变更失败: {}", e.getMessage());
        }
        return map;
    }

    private static void recordFile(Path root, Path file, Map<String, Entry> map) {
        Path rel = root.relativize(file);
        for (int i = 0; i < rel.getNameCount() - 1; i++) {
            if (IGNORED.contains(rel.getName(i).toString())) {
                return;
            }
        }
        try {
            map.put(rel.toString().replace('\\', '/'),
                new Entry(Files.size(file), Files.getLastModifiedTime(file).toMillis()));
        } catch (IOException e) {
            LOG.trace("跳过不可读文件 {}: {}", file, e.getMessage());
        }
    }
}
