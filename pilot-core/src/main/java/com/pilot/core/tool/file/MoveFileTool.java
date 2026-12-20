package com.pilot.core.tool.file;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

/**
 * 跨平台移动或重命名工作区内的普通文件，自动创建目标父目录并写入运行快照以支持回滚。
 */
@ToolMeta(name = ToolNames.MOVE_FILE)
public final class MoveFileTool extends FileWriteTool<MoveFileTool.Args> {
    public record Args(@Param(required = true, desc = "工作区内源文件的相对路径（仅支持普通文件）") String source,
        @Param(required = true, desc = "工作区内目标文件的相对路径，不存在的父目录会自动创建") String destination,
        @Param(required = false, desc = "可选：目标文件已存在时是否允许覆盖，默认 false") boolean overwrite) {
    }

    public MoveFileTool(PathValidator paths) {
        this(paths, SnapshotSink.none(), ReadGuard.allowAll());
    }

    public MoveFileTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads) {
        super(Args.class, paths, snapshots, reads);
    }

    @Override
    protected ToolResult executeResult(Args args) {
        String rawSource = args.source();
        String rawDest = args.destination();
        boolean overwrite = args.overwrite();
        Path source;
        Path dest;
        try {
            source = paths.resolveWritableLeaf(rawSource);
            dest = paths.resolveWritableLeaf(rawDest);
        } catch (RuntimeException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        }
        if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
            return ToolResult.text("ERROR: 源文件不存在: " + rawSource);
        }
        if (Files.isSymbolicLink(source) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            return ToolResult.text("ERROR: 仅支持移动普通文件，不支持目录或符号链接: " + rawSource);
        }
        if (source.toString().equals(dest.toString())) {
            return ToolResult.text("ERROR: 源路径与目标路径相同: " + rawSource);
        }
        boolean caseOnlyRename = false;
        if (Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) {
            try {
                caseOnlyRename = !Files.isSymbolicLink(dest) && Objects.equals(source.getParent(), dest.getParent())
                    && source.getFileName() != null && dest.getFileName() != null
                    && source.getFileName().toString().equalsIgnoreCase(dest.getFileName().toString())
                    && Files.isSameFile(source, dest);
            } catch (IOException failure) {
                return ToolResult.text("ERROR: 移动失败: " + failure.getMessage());
            }
            if (!caseOnlyRename) {
                if (!overwrite) {
                    return ToolResult.text("ERROR: 目标文件已存在（如需覆盖请显式传 overwrite=true）: " + rawDest);
                }
                if (Files.isSymbolicLink(dest) || !Files.isRegularFile(dest, LinkOption.NOFOLLOW_LINKS)) {
                    return ToolResult.text("ERROR: 目标不是普通文件，无法覆盖: " + rawDest);
                }
            }
        }
        if (dest.getParent() == null) {
            return ToolResult.text("ERROR: 非法目标路径: " + rawDest);
        }
        boolean overwritingExisting = !caseOnlyRename && overwrite && Files.exists(dest, LinkOption.NOFOLLOW_LINKS);
        if (reads != null) {
            if (overwritingExisting) {
                if (!reads.isObserved(source) && !isLikelyBinary(source)) {
                    return ToolResult.text("ERROR: 移动前请先读取源文件: " + rawSource);
                }
                if (reads.isObserved(source) && !reads.isFresh(source)) {
                    return ToolResult.text("ERROR: 源文件已发生外部变更，请重新读取后再移动: " + rawSource);
                }
                if (!reads.isObserved(dest)) {
                    return ToolResult.text("ERROR: 覆盖已有目标文件前请先读取: " + rawDest);
                }
                if (!reads.isFresh(dest)) {
                    return ToolResult.text("ERROR: 目标文件已发生外部变更，请重新读取后再覆盖: " + rawDest);
                }
            } else if (reads.isObserved(source) && !reads.isFresh(source)) {
                return ToolResult.text("ERROR: 源文件已发生外部变更，请重新读取后再移动: " + rawSource);
            }
        }
        String srcShown = paths.display(source);
        String destShown = paths.display(dest);
        try {
            Files.createDirectories(dest.getParent());
            snapshots.beforeWrite(source);
            snapshots.beforeWrite(dest);
            if (caseOnlyRename) {
                Path temporary = source.resolveSibling(".pilot-move-" + UUID.randomUUID());
                Files.move(source, temporary);
                try {
                    Files.move(temporary, dest);
                } catch (IOException failure) {
                    try {
                        Files.move(temporary, source);
                    } catch (IOException rollbackFailure) {
                        failure.addSuppressed(rollbackFailure);
                    }
                    throw failure;
                }
            } else if (overwrite) {
                Files.move(source, dest, StandardCopyOption.REPLACE_EXISTING);
            } else {
                Files.move(source, dest);
            }
            snapshots.afterWrite(source);
            snapshots.afterWrite(dest);
            reads.observed(dest);
            reads.noteWrite();
            return new ToolResult("已移动 " + srcShown + " → " + destShown, List.of(srcShown, destShown), List.of());
        } catch (IOException e) {
            return ToolResult.text("ERROR: 移动失败: " + e.getMessage());
        }
    }

    @Override
    public String changedPath(ToolCall call) {
        return null;
    }

    @Override
    public List<String> writtenPaths(Map<String, Object> args) {
        if (args == null) {
            return List.of();
        }
        List<String> paths = new java.util.ArrayList<>();
        for (String key : List.of("source", "destination")) {
            Object value = args.get(key);
            if (value instanceof String path && !path.isBlank()) {
                paths.add(path);
            }
        }
        return paths;
    }

    private static boolean isLikelyBinary(Path file) {
        try (var in = Files.newInputStream(file)) {
            byte[] buf = new byte[4096];
            int n = in.read(buf);
            for (int i = 0; i < n; i++) {
                if (buf[i] == 0) {
                    return true;
                }
            }
            return false;
        } catch (IOException ignored) {
            return false;
        }
    }

}
