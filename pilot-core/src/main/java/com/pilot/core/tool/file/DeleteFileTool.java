package com.pilot.core.tool.file;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 删除工作区内的单个普通文件，并在删除前写入运行快照以便回滚；拒绝目录、符号链接与未读文件
 */
@ToolMeta(name = ToolNames.DELETE_FILE)
public class DeleteFileTool extends FileWriteTool<DeleteFileTool.Args> {

    public record Args(
            @Param(required = true, desc = "工作区内待删除的相对文件路径（仅支持普通文件）") String path) {
    }

    public DeleteFileTool(PathValidator paths) {
        this(paths, SnapshotSink.none(), ReadGuard.allowAll());
    }

    public DeleteFileTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads) {
        super(Args.class, paths, snapshots, reads);
    }

    /** 删除单个普通文件：先拦住目录、软链及未读/被外改文件，再拍写前快照并执行删除 */
    @Override
    protected ToolResult executeResult(Args args) {
        // 1. 解析末段可写路径（不跟随软链），核验目标是真实存在的普通文件
        String rawPath = args.path();
        Path file;
        try {
            file = paths.resolveWritableLeaf(rawPath);
        } catch (RuntimeException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        }
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return ToolResult.text("ERROR: 文件不存在: " + rawPath);
        }
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return ToolResult.text("ERROR: 仅支持删除普通文件，不支持删除目录或符号链接: " + rawPath);
        }

        // 2. 强制先读后删与新鲜度校验（临时产物等豁免名单除外），防止盲删或误删用户刚改过的文件
        if (!reads.isObserved(file) && !ReadGuard.isExemptFromReadBeforeDelete(file)) {
            return ToolResult.text("ERROR: 本次运行尚未读取过 " + rawPath + "，请先 read_file 确认内容后再删除。");
        }
        if (reads.isObserved(file) && !reads.isFresh(file)) {
            return ToolResult.text("ERROR: 文件 " + rawPath + " 自上次读取后已被外部修改，请先 read_file 确认最新内容后再删除。");
        }

        // 3. 删除前留运行快照以便一键回滚，删除后同步写后状态
        String shown = paths.display(file);
        try {
            snapshots.beforeWrite(file);
            Files.delete(file);
            snapshots.afterWrite(file);
            reads.noteWrite();
            return new ToolResult("已删除 " + shown, List.of(shown), List.of());
        } catch (IOException e) {
            return ToolResult.text("ERROR: 删除失败: " + e.getMessage());
        }
    }

    @Override
    public String changedPath(ToolCall call) {
        return ToolSupport.changedWorkspacePath(paths, call);
    }

    @Override
    public List<String> writtenPaths(Map<String, Object> args) {
        Object path = args == null ? null : args.get("path");
        return path instanceof String value && !value.isBlank() ? List.of(value) : List.of();
    }
}
