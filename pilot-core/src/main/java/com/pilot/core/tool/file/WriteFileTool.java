package com.pilot.core.tool.file;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.util.FileTrees;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 整文件写入工具：创建新文件或覆盖已有文件（覆盖前强制执行先读后写校验，并保持原编码与换行风格）
 */
@ToolMeta(name = ToolNames.WRITE_FILE)
public class WriteFileTool extends FileWriteTool<WriteFileTool.Args> {

    public record Args(
            @Param(required = true, desc = "工作区内的相对文件路径；不存在时创建，存在时覆盖") String path,
            @Param(required = true, strip = false, desc = "文件的完整新内容；会替换原文件全部内容") String content) {
    }

    private final PostEditDiagnostics diagnostics; // 写后内联诊断钩子

    public WriteFileTool(PathValidator paths) {
        this(paths, SnapshotSink.none(), ReadGuard.allowAll(), PostEditDiagnostics.none());
    }

    public WriteFileTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads,
                         PostEditDiagnostics diagnostics) {
        super(Args.class, paths, snapshots, reads);
        this.diagnostics = diagnostics == null ? PostEditDiagnostics.none() : diagnostics;
    }

    /** 执行整文件新建或覆盖：先做路径与读守卫校验，保留原编码和换行符原子落盘，最后追加写后语法诊断。 */
    @Override
    protected ToolResult executeResult(Args args) {
        // 解析可写路径，已存在文件必须通过“普通文件 + 先读后写 + 未被外部改动”检查
        String rawPath = args.path();
        String content = args.content() == null ? "" : args.content();
        Path file;
        try {
            file = paths.resolveWritable(rawPath);
        } catch (RuntimeException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        }
        if (file.getParent() == null) {
            return ToolResult.text("ERROR: 非法路径: " + rawPath);
        }

        boolean existed = Files.exists(file, LinkOption.NOFOLLOW_LINKS);
        String validationError = existed ? validateExistingTarget(file, rawPath) : null;
        if (validationError != null) return ToolResult.text(validationError);

        // 覆盖已有文件时先读回原编码与换行符，确保不破坏原文件格式
        String shown = paths.display(file);
        ExistingLoad loaded = loadExistingFile(file, shown, existed);
        if (loaded.error != null) return ToolResult.text(loaded.error);
        EditableText.DecodedText existingDecoded = loaded.decoded;
        String beforeText = existingDecoded == null ? null : existingDecoded.text();

        String contentToWrite = preserveExistingEol(content, beforeText);
        byte[] encodedBytes = existingDecoded != null
                ? existingDecoded.encode(contentToWrite)
                : contentToWrite.getBytes(StandardCharsets.UTF_8);

        // 写前抓诊断基线与快照，原子写盘后更新读守卫并追加净新增语法报错
        Object diagBaseline = PostEditDiagnostics.captureBaselineSafe(diagnostics, List.of(file));
        String baseResult;
        try {
            Files.createDirectories(file.getParent());
            snapshots.beforeWrite(file);
            FileTrees.writeAtomic(file, encodedBytes);
            snapshots.afterWrite(file);
            reads.observed(file);
            reads.noteWrite();
            baseResult = "已写入 " + shown + "（" + encodedBytes.length + " 字节，"
                    + (int) contentToWrite.lines().count() + " 行" + (existed ? "，整文件覆盖" : "，新建") + "）";
        } catch (IOException e) {
            return ToolResult.text("ERROR: 写入失败: " + e.getMessage());
        }

        FastSyntaxDiagnostics.FileDelta delta = new FastSyntaxDiagnostics.FileDelta(
                file, shown, beforeText, contentToWrite);
        String finalText = FastSyntaxDiagnostics.appendWithPostEdit(
                baseResult, diagnostics, List.of(file), List.of(delta), diagBaseline);
        return new ToolResult(finalText, List.of(shown), List.of());
    }

    /** 覆盖已有文件前的三重校验：拒绝目录和软链、要求先读过且期间未被外部修改。 */
    private String validateExistingTarget(Path file, String rawPath) {
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return "ERROR: 仅支持写入普通文件，不支持目录或符号链接: " + rawPath;
        }
        if (!reads.isObserved(file)) {
            return "ERROR: 本次运行尚未读取过 " + rawPath + "，整文件覆盖前先 read_file 确认内容；只想改一小段请用 edit_file。";
        }
        if (!reads.isFresh(file)) {
            return "ERROR: 文件 " + rawPath + " 自上次读取后已被外部修改，请重新 read_file 后再写。";
        }
        return null;
    }

    /** 覆盖前按编码嗅探读回原文件；若原文件是二进制或过大则拒绝覆盖。 */
    private static ExistingLoad loadExistingFile(Path file, String shown, boolean existed) {
        if (!existed) return new ExistingLoad(null, null);
        try {
            return new ExistingLoad(EditableText.readDecodedForReplacement(file, shown), null);
        } catch (IllegalArgumentException e) {
            return new ExistingLoad(null, "ERROR: " + e.getMessage());
        } catch (IOException e) {
            return new ExistingLoad(null, "ERROR: 读取原文件失败: " + e.getMessage());
        }
    }

    private static class ExistingLoad {

        private final EditableText.DecodedText decoded; // 原文件解码结果
        private final String error; // 读取失败提示

        private ExistingLoad(EditableText.DecodedText decoded, String error) {
            this.decoded = decoded;
            this.error = error;
        }
    }

    /** 如果原文件主要使用 CRLF 或 CR 换行，把待写入内容转换成同样的换行符避免整文件 git diff 变红。 */
    private static String preserveExistingEol(String content, String beforeText) {
        if (beforeText == null || (beforeText.indexOf('\n') < 0 && beforeText.indexOf('\r') < 0)) {
            return content;
        }
        String body = beforeText.startsWith("\uFEFF") ? beforeText.substring(1) : beforeText;
        String eol = ExactEditBatch.dominantEol(body);
        if ("\n".equals(eol)) {
            return content;
        }
        return content.replace("\r\n", "\n").replace('\r', '\n').replace("\n", eol);
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        return ApprovalDiffPreview.forWrite(args);
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        Object path = args == null ? null : args.get("path");
        return path instanceof String value && FileWriteTool.isSensitiveTarget(paths, value);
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
