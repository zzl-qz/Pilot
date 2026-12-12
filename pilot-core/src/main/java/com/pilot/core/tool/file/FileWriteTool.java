package com.pilot.core.tool.file;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.permission.SensitiveFileGuard;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;

/** 工作区文件写入类类型化工具公共基类：统一持有路径校验、快照与先读后改守卫。 */
abstract class FileWriteTool<T> extends BoundTool<T> implements WritesFiles {
    protected final PathValidator paths;
    protected final SnapshotSink snapshots;
    protected final ReadGuard reads;

    FileWriteTool(Class<T> argsType, PathValidator paths, SnapshotSink snapshots, ReadGuard reads) {
        super(argsType);
        this.paths = Objects.requireNonNull(paths, "paths must not be null");
        this.snapshots = Objects.requireNonNull(snapshots, "snapshots must not be null");
        this.reads = reads == null ? ReadGuard.allowAll() : reads;
    }

    @Override
    public String execute(T args) {
        return executeResult(args).text();
    }

    /** 检查原始路径及经工作区/符号链接规范化后的真实目标路径是否命中敏感凭据守卫。 */
    static boolean isSensitiveTarget(PathValidator validator, String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return false;
        }
        if (SensitiveFileGuard.isSensitivePath(rawPath)) {
            return true;
        }
        if (validator == null) {
            return false;
        }
        try {
            Path resolved = validator.resolve(rawPath);
            if (SensitiveFileGuard.isSensitivePath(resolved.toString())) {
                return true;
            }
            Path parent = resolved.getParent();
            Path fileName = resolved.getFileName();
            if (parent != null && fileName != null && Files.exists(parent)) {
                return SensitiveFileGuard.isSensitivePath(parent.toRealPath().resolve(fileName).toString());
            }
        } catch (RuntimeException | IOException ignored) {
            return false;
        }
        return false;
    }

    /** 修改、创建、删除或移动敏感凭据/私钥文件时，即便在 AUTO 模式下也要求用户明确审批确认。 */
    @Override
    public boolean confirm(Map<String, Object> args) {
        if (writtenPaths(args).stream().anyMatch(path -> isSensitiveTarget(paths, path))) {
            return true;
        }
        if (args == null) {
            return false;
        }
        for (String key : java.util.List.of("path", "from", "to", "source", "target")) {
            Object raw = args.get(key);
            if (raw instanceof String value && isSensitiveTarget(paths, value)) {
                return true;
            }
        }
        return false;
    }
}
