package com.pilot.core.nativebridge;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import tools.jackson.databind.JsonNode;

/**
 * 基于 Rust {@code notify}（FSEvents / inotify / ReadDirectoryChangesW）的增量文件变更监听器。
 */
public final class PilotNativeWatcher implements AutoCloseable {
    public record DrainResult(boolean active, boolean overflowed, List<String> changedPaths) {
    }

    private final long handleId;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private PilotNativeWatcher(long handleId) {
        this.handleId = handleId;
    }

    /** 在指定工作区启动原生文件监听；原生库不可用或系统拒绝监听时返回空。 */
    public static Optional<PilotNativeWatcher> start(Path root) {
        if (root == null) {
            return Optional.empty();
        }
        Optional<JsonNode> data =
            PilotNativeLibrary.call("watch.start", Map.of("root", root.toAbsolutePath().normalize().toString()));
        if (data.isEmpty()) {
            return Optional.empty();
        }
        long id = data.get().path("handle_id").asLong(0L);
        return id > 0L ? Optional.of(new PilotNativeWatcher(id)) : Optional.empty();
    }

    /** 拉取并清空自上次调用以来发生变化的相对路径列表。 */
    public DrainResult drain() {
        if (closed.get()) {
            return new DrainResult(false, false, List.of());
        }
        Optional<JsonNode> raw = PilotNativeLibrary.call("watch.drain", Map.of("handle_id", handleId));
        if (raw.isEmpty()) {
            return new DrainResult(false, true, List.of());
        }
        JsonNode data = raw.get();
        List<String> paths = new ArrayList<>();
        JsonNode arr = data.path("changed_paths");
        if (arr.isArray()) {
            for (JsonNode n : arr) {
                String p = n.asString("");
                if (!p.isBlank()) {
                    paths.add(p);
                }
            }
        }
        return new DrainResult(data.path("active").asBoolean(false), data.path("overflowed").asBoolean(false),
            List.copyOf(paths));
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            PilotNativeLibrary.call("watch.stop", Map.of("handle_id", handleId));
        }
    }
}
