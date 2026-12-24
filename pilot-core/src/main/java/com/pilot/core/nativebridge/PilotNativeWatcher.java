package com.pilot.core.nativebridge;

import tools.jackson.databind.JsonNode;

import java.lang.ref.Cleaner;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 基于 Rust notify（FSEvents / inotify / ReadDirectoryChangesW）的增量文件变更监听器
 * <p>
 * 同时注册 Cleaner 兜底回收，即使调用方遗漏显式 close()，GC 也会释放原生句柄与监听线程。
 */
public class PilotNativeWatcher implements AutoCloseable {

    private static final Cleaner CLEANER = Cleaner.create(); // 原生监听句柄 GC 兜底清理器

    public record DrainResult(boolean active, boolean overflowed, List<String> changedPaths) {
    }

    private final long handleId; // Rust 侧原生监听器句柄 ID
    private final AtomicBoolean closed; // 幂等关闭标记
    private final Cleaner.Cleanable cleanable; // 绑定的清理回调句柄

    private PilotNativeWatcher(long handleId) {
        this.handleId = handleId;
        this.closed = new AtomicBoolean(false);
        this.cleanable = CLEANER.register(this, new StopAction(handleId, this.closed));
    }

    /**
     * 在指定工作区启动原生文件监听；原生库不可用或系统拒绝监听时返回空
     */
    public static Optional<PilotNativeWatcher> start(Path root) {
        if (root == null) {
            return Optional.empty();
        }
        Optional<JsonNode> data = PilotNativeLibrary.call("watch.start",
                Map.of("root", root.toAbsolutePath().normalize().toString()));
        if (data.isEmpty()) {
            return Optional.empty();
        }
        long id = data.get().path("handle_id").asLong(0L);
        return id > 0L ? Optional.of(new PilotNativeWatcher(id)) : Optional.empty();
    }

    /**
     * 拉取并清空自上次调用以来发生变化的相对路径列表
     */
    public DrainResult drain() {
        if (closed.get()) {
            return new DrainResult(false, false, List.of());
        }
        Optional<JsonNode> raw = PilotNativeLibrary.call("watch.drain", Map.of("handle_id", handleId));
        if (raw.isEmpty()) {
            return new DrainResult(false, true, List.of());
        }
        JsonNode data = raw.get();
        return new DrainResult(
                data.path("active").asBoolean(false),
                data.path("overflowed").asBoolean(false),
                parseChangedPaths(data.path("changed_paths")));
    }

    private static List<String> parseChangedPaths(JsonNode arr) {
        if (!arr.isArray()) return List.of();
        List<String> paths = new ArrayList<>();
        for (JsonNode n : arr) {
            String path = n.asString("");
            if (!path.isBlank()) paths.add(path);
        }
        return List.copyOf(paths);
    }

    @Override
    public void close() {
        cleanable.clean();
    }

    private static class StopAction implements Runnable {
        private final long handleId; // 待停止的原生监听句柄 ID
        private final AtomicBoolean closed; // 与外层共享的幂等关闭标记

        private StopAction(long handleId, AtomicBoolean closed) {
            this.handleId = handleId;
            this.closed = closed;
        }

        @Override
        public void run() {
            if (closed.compareAndSet(false, true)) {
                PilotNativeLibrary.call("watch.stop", Map.of("handle_id", handleId));
            }
        }
    }
}
