package com.pilot.core.tool.file;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

/**
 * 工作区新文件创建工具：自动创建父目录，已存在的文件拒绝覆盖（引导使用 {@code edit_file}）
 */
public class CreateFileTool extends CreateFileOperation implements WritesFiles {

    private final SnapshotSink snapshots; // 写前写后快照接收器
    private final PostEditDiagnostics diagnostics; // 写后内联诊断钩子

    public CreateFileTool(PathValidator paths) {
        this(paths, SnapshotSink.none());
    }

    public CreateFileTool(PathValidator paths, SnapshotSink snapshots) {
        this(paths, snapshots, ReadGuard.allowAll());
    }

    public CreateFileTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads) {
        this(paths, snapshots, reads, PostEditDiagnostics.none());
    }

    public CreateFileTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads,
                          PostEditDiagnostics diagnostics) {
        super(paths, reads);
        this.snapshots = Checks.isNotNull(snapshots, "snapshots 不能为空");
        this.diagnostics = diagnostics == null ? PostEditDiagnostics.none() : diagnostics;
    }

    /** 排他新建文件（CREATE_NEW 防竞态覆写），落盘后登记已读并拼接写后语法与内联诊断 */
    @Override
    String create(Path file, String rawPath, String content) {
        if (file.getParent() == null) {
            return "ERROR: 非法路径: " + rawPath;
        }

        Object diagBaseline = PostEditDiagnostics.captureBaselineSafe(diagnostics, List.of(file));
        boolean created = false;
        String baseResult;
        try {
            Files.createDirectories(file.getParent());
            snapshots.beforeWrite(file);
            byte[] payload = content.getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                created = true;
                out.write(payload);
            }
            snapshots.afterWrite(file);
            // 刚创建的文件视为已读，避免后续 edit_file 被先读后改拦截
            reads.observed(file);
            reads.noteWrite();
            baseResult = "已创建 " + paths.display(file) + "（" + payload.length + " 字节，"
                    + (int) content.lines().count() + " 行）";
        } catch (IOException e) {
            deleteCreatedFileBestEffort(file, created);
            return "ERROR: 创建失败: " + e.getMessage();
        }

        String shown = paths.display(file);
        FastSyntaxDiagnostics.FileDelta delta = new FastSyntaxDiagnostics.FileDelta(file, shown, null, content);
        return FastSyntaxDiagnostics.appendWithPostEdit(baseResult, diagnostics, List.of(file), List.of(delta),
                diagBaseline);
    }

    /** 创建中途写盘失败时尽力删掉残缺文件，不掩盖主 IOException */
    private static void deleteCreatedFileBestEffort(Path file, boolean created) {
        if (!created) return;
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // 清理失败不覆盖主异常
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
