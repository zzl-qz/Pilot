package com.pilot.core.tool.file;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 跨平台移动或重命名工作区内的普通文件：自动创建目标父目录、兼容大小写不敏感文件系统重命名并写入运行快照
 */
@ToolMeta(name = ToolNames.MOVE_FILE)
public class MoveFileTool extends FileWriteTool<MoveFileTool.Args> {

    private static final List<String> WRITTEN_KEYS = List.of("source", "destination");

    public record Args(
            @Param(required = true, desc = "工作区内源文件的相对路径（仅支持普通文件）") String source,
            @Param(required = true, desc = "工作区内目标文件的相对路径，不存在的父目录会自动创建") String destination,
            @Param(required = false, desc = "可选：目标文件已存在时是否允许覆盖，默认 false") boolean overwrite) {
    }

    public MoveFileTool(PathValidator paths) {
        this(paths, SnapshotSink.none(), ReadGuard.allowAll());
    }

    public MoveFileTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads) {
        super(Args.class, paths, snapshots, reads);
    }

    /** 执行普通文件移动或重命名：校验路径、目标冲突和读守卫，记录写前写后快照后落盘。 */
    @Override
    protected ToolResult executeResult(Args args) {
        // 解析源/目标可写叶子路径，只允许移动普通文件，拒绝目录、符号链接与原地不动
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

        // 检查目标是否存在，并识别 Windows/macOS 同目录仅大小写变更的重命名
        DestinationCheck destCheck = inspectDestination(source, dest, rawDest, overwrite);
        if (destCheck.error != null) return ToolResult.text(destCheck.error);
        boolean caseOnlyRename = destCheck.caseOnlyRename;
        if (dest.getParent() == null) {
            return ToolResult.text("ERROR: 非法目标路径: " + rawDest);
        }

        // 检查先读后改与新鲜度守卫，防止盲覆盖未读过的目标或过期的源文件
        boolean overwritingExisting = !caseOnlyRename && overwrite && Files.exists(dest, LinkOption.NOFOLLOW_LINKS);
        String guardError = checkReadGuard(source, dest, rawSource, rawDest, overwritingExisting);
        if (guardError != null) {
            return ToolResult.text(guardError);
        }

        // 建父目录、记写前快照、执行移动（仅大小写改名走两步中转），再补写后快照与读标记
        String srcShown = paths.display(source);
        String destShown = paths.display(dest);
        try {
            Files.createDirectories(dest.getParent());
            snapshots.beforeWrite(source);
            snapshots.beforeWrite(dest);
            if (caseOnlyRename) {
                moveCaseOnly(source, dest);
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

    /** 校验读守卫：覆盖已有目标时要求源（非二进制）和目标都已读且未过期，普通移动只核对已读源的新鲜度。 */
    private String checkReadGuard(Path source, Path dest, String rawSource, String rawDest,
                                  boolean overwritingExisting) {
        if (reads == null) {
            return null;
        }

        // 覆盖已有文件风险高：源文本与被覆盖目标都必须先读过且没被外部改过
        if (overwritingExisting) {
            if (!reads.isObserved(source) && !isLikelyBinary(source)) {
                return "ERROR: 移动前请先读取源文件: " + rawSource;
            }
            if (reads.isObserved(source) && !reads.isFresh(source)) {
                return "ERROR: 源文件已发生外部变更，请重新读取后再移动: " + rawSource;
            }
            if (!reads.isObserved(dest)) {
                return "ERROR: 覆盖已有目标文件前请先读取: " + rawDest;
            }
            if (!reads.isFresh(dest)) {
                return "ERROR: 目标文件已发生外部变更，请重新读取后再覆盖: " + rawDest;
            }
            return null;
        }

        // 非覆盖移动：如果之前读过源文件，确认它期间没被外部改过
        if (reads.isObserved(source) && !reads.isFresh(source)) {
            return "ERROR: 源文件已发生外部变更，请重新读取后再移动: " + rawSource;
        }
        return null;
    }

    /** 大小写不敏感文件系统上的同文件改名：先移到同目录临时名再改目标名，第二步失败时尽力回滚。 */
    private static void moveCaseOnly(Path source, Path dest) throws IOException {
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
        List<String> written = new ArrayList<>();
        for (String key : WRITTEN_KEYS) {
            Object value = args.get(key);
            if (value instanceof String path && !path.isBlank()) {
                written.add(path);
            }
        }
        return written;
    }

    /** 检查目标路径是否已存在：区分同文件仅大小写改名、未授权覆盖以及非普通文件目标。 */
    private static DestinationCheck inspectDestination(Path source, Path dest, String rawDest, boolean overwrite) {
        if (!Files.exists(dest, LinkOption.NOFOLLOW_LINKS)) return new DestinationCheck(false, null);

        // 在 macOS/Windows 上同目录仅改大小写时 Files.exists 会返回 true，用 isSameFile 识别真身
        boolean caseOnly;
        try {
            caseOnly = !Files.isSymbolicLink(dest)
                    && Objects.equals(source.getParent(), dest.getParent())
                    && source.getFileName() != null
                    && dest.getFileName() != null
                    && source.getFileName().toString().equalsIgnoreCase(dest.getFileName().toString())
                    && Files.isSameFile(source, dest);
        } catch (IOException failure) {
            return new DestinationCheck(false, "ERROR: 移动失败: " + failure.getMessage());
        }
        if (caseOnly) return new DestinationCheck(true, null);

        // 非同文件改名时，必须显式传 overwrite=true 且目标不能是目录或符号链接
        if (!overwrite) {
            return new DestinationCheck(false, "ERROR: 目标文件已存在（如需覆盖请显式传 overwrite=true）: " + rawDest);
        }
        if (Files.isSymbolicLink(dest) || !Files.isRegularFile(dest, LinkOption.NOFOLLOW_LINKS)) {
            return new DestinationCheck(false, "ERROR: 目标不是普通文件，无法覆盖: " + rawDest);
        }
        return new DestinationCheck(false, null);
    }

    private static boolean isLikelyBinary(Path file) {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[4096];
            return containsZeroByte(buf, in.read(buf));
        } catch (IOException ignored) {
            return false;
        }
    }

    private static boolean containsZeroByte(byte[] buf, int count) {
        for (int i = 0; i < count; i++) {
            if (buf[i] == 0) return true;
        }
        return false;
    }

    private static class DestinationCheck {

        private final boolean caseOnlyRename; // 是否为大小写不敏感文件系统上的同文件改名
        private final String error; // 校验失败错误提示（通过时为 null）

        private DestinationCheck(boolean caseOnlyRename, String error) {
            this.caseOnlyRename = caseOnlyRename;
            this.error = error;
        }
    }
}
