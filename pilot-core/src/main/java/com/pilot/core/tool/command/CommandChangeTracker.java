package com.pilot.core.tool.command;

import java.nio.file.Path;
import java.util.List;

/**
 * 命令执行前后工作区文件变更追踪契约；支持将句柄持久化以供后台命令在后续轮次完成核对
 */
public interface CommandChangeTracker {

    Handle begin(Path workspace);

    Result finish(Handle handle);

    record Handle(String runId, String id) {
        public Handle {
            runId = runId == null ? "" : runId;
            id = id == null ? "" : id;
        }

        public boolean active() {
            return !runId.isBlank() && !id.isBlank();
        }

        public static Handle none() {
            return new Handle("", "");
        }
    }

    record Result(List<String> changedPaths, boolean complete, String warning) {
        public Result {
            changedPaths = changedPaths == null ? List.of() : changedPaths.stream()
                .filter(path -> path != null && !path.isBlank()).map(String::strip).distinct().sorted().toList();
            warning = warning == null ? "" : warning.strip();
        }

        public static Result empty() {
            return new Result(List.of(), true, "");
        }
    }

    static CommandChangeTracker none() {
        return new CommandChangeTracker() {
            @Override
            public Handle begin(Path workspace) {
                return Handle.none();
            }

            @Override
            public Result finish(Handle handle) {
                return Result.empty();
            }
        };
    }

    /**
     * 轻量跨平台文件状态追踪器（用于 Headless CLI 与隔离环境，避免 run_command 改文件逃逸验证门禁）
     */
    static CommandChangeTracker fileStats() {
        return new FileStatChangeTracker();
    }
}
