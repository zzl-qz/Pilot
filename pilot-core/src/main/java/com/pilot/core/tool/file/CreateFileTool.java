package com.pilot.core.tool.file;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.workspace.PathValidator;

/** 在工作区内创建新文件，父目录自动创建；已存在的文件不覆盖，要求模型改用 edit_file。 */
public final class CreateFileTool extends CreateFileOperation implements WritesFiles {
    private final SnapshotSink snapshots;
    private final PostEditDiagnostics diagnostics;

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
        this.snapshots = java.util.Objects.requireNonNull(snapshots, "snapshots must not be null");
        this.diagnostics = diagnostics == null ? PostEditDiagnostics.none() : diagnostics;
    }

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
            try (var out = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                created = true;
                out.write(payload);
            }
            snapshots.afterWrite(file);
            // 刚创建的文件视为已读：后续 edit_file 不会被「先读后改」拦截
            reads.observed(file);
            reads.noteWrite();
            baseResult =
                "已创建 " + paths.display(file) + "（" + payload.length + " 字节，" + (int)content.lines().count() + " 行）";
        } catch (IOException e) {
            if (created) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                    // 清理失败不覆盖主异常
                }
            }
            return "ERROR: 创建失败: " + e.getMessage();
        }
        String shown = paths.display(file);
        FastSyntaxDiagnostics.FileDelta delta = new FastSyntaxDiagnostics.FileDelta(file, shown, null, content);
        return FastSyntaxDiagnostics.appendWithPostEdit(baseResult, diagnostics, List.of(file), List.of(delta),
            diagBaseline);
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
