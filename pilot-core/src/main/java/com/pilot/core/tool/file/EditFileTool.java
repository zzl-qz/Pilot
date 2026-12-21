package com.pilot.core.tool.file;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.pilot.core.edit.EditTransaction;
import com.pilot.core.message.ToolCall;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.ToolSupport;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.runtime.EditOscillationTracker;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.util.FileTrees;
import com.pilot.core.workspace.PathValidator;

/**
 * 精确文本替换与跨文件原子编辑工具：支持单文件替换、同文件多处 edits，以及基于 {@link EditTransaction}
 * 的跨文件原子批量修改/新建（任意文件或 hunk 失败整体回滚，零半改状态）。
 */
public final class EditFileTool extends EditFileOperation implements WritesFiles {
    static final int SMALL_FILE_WRITE_HINT_MAX_LINES = 150;

    private final SnapshotSink snapshots;
    private final PostEditDiagnostics diagnostics;
    private final EditOscillationTracker oscillationTracker;

    private record StagedFile(Path file, String rawPath, String displayPath, boolean create, String summaryLine,
        ExactEditBatch.Applied applied, FastSyntaxDiagnostics.FileDelta syntaxDelta) {
    }

    public EditFileTool(PathValidator paths) {
        this(paths, SnapshotSink.none());
    }

    public EditFileTool(PathValidator paths, SnapshotSink snapshots) {
        this(paths, snapshots, ReadGuard.allowAll());
    }

    public EditFileTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads) {
        this(paths, snapshots, reads, PostEditDiagnostics.none());
    }

    public EditFileTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads, PostEditDiagnostics diagnostics) {
        this(paths, snapshots, reads, diagnostics, EditOscillationTracker.forGuard(reads));
    }

    public EditFileTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads, PostEditDiagnostics diagnostics,
        EditOscillationTracker oscillationTracker) {
        super(paths, reads);
        this.snapshots = Objects.requireNonNull(snapshots, "snapshots must not be null");
        this.diagnostics = diagnostics == null ? PostEditDiagnostics.none() : diagnostics;
        this.oscillationTracker =
            oscillationTracker == null ? EditOscillationTracker.forGuard(reads) : oscillationTracker;
    }

    @Override
    String edit(Path file, String rawPath, List<ExactEditBatch.Edit> edits) {
        if (!Files.exists(file)) {
            return "ERROR: 文件不存在: " + rawPath + WorkspacePathSuggester.formatHint(paths, rawPath, true);
        }
        if (!Files.isRegularFile(file)) {
            return "ERROR: 不是普通文件: " + rawPath;
        }
        String guardError = checkObserved(file, rawPath, true);
        if (guardError != null) {
            return guardError;
        }
        Object diagBaseline;
        String baseResult;
        String display;
        boolean oscillating;
        FastSyntaxDiagnostics.FileDelta syntaxDelta;
        try {
            EditableText.DecodedText decoded = null;
            ExactEditBatch.Applied applied;
            try {
                decoded = EditableText.readDecodedForReplacement(file, rawPath);
                applied = ExactEditBatch.apply(decoded.text(), edits, rawPath);
            } catch (IllegalArgumentException e) {
                reads.invalidateDeliveredView(file);
                int lineCount = decoded == null ? -1 : countLines(decoded.text());
                return formatMatchFailure(null, e.getMessage(), lineCount);
            }
            diagBaseline = PostEditDiagnostics.captureBaselineSafe(diagnostics, List.of(file));
            snapshots.beforeWrite(file);
            guardError = checkObserved(file, rawPath, true);
            if (guardError != null) {
                return guardError;
            }
            FileTrees.writeAtomic(file, decoded.encode(applied.content()));
            snapshots.afterWrite(file);
            reads.observedEdit(file, applied.changes());
            reads.noteWrite();
            oscillating = oscillationTracker.recordEdit(file, decoded.text(), applied.content());
            display = paths.display(file);
            String summary = formatSingleEditSummary(display, applied);
            String preview = ExactEditBatch.formatPostEditPreview(applied.content(), applied.postEditRanges());
            baseResult = preview.isEmpty() ? summary : summary + "\n" + preview;
            syntaxDelta = new FastSyntaxDiagnostics.FileDelta(file, display, decoded.text(), applied.content());
        } catch (IOException e) {
            return "ERROR: 写入失败: " + e.getMessage();
        }
        String withDiagnostics = appendAllDiagnostics(baseResult, List.of(file), List.of(syntaxDelta), diagBaseline);
        return oscillating ? withDiagnostics + "\n" + EditOscillationTracker.formatWarning(display) : withDiagnostics;
    }

    @Override
    ToolResult editFiles(List<FileSpec> specs) {
        List<FileSpec> mergedSpecs = new ArrayList<>(specs.size());
        Map<Path, Integer> indexByPath = new LinkedHashMap<>();
        for (FileSpec spec : specs) {
            Path file;
            try {
                file = resolveTarget(spec.rawPath());
            } catch (RuntimeException e) {
                return ToolResult.text("ERROR: " + e.getMessage());
            }
            Path normalized = file.toAbsolutePath().normalize();
            Integer existingIdx = indexByPath.get(normalized);
            if (existingIdx == null) {
                indexByPath.put(normalized, mergedSpecs.size());
                mergedSpecs.add(spec);
                continue;
            }
            FileSpec existing = mergedSpecs.get(existingIdx);
            if (existing.create() || spec.create()) {
                return ToolResult.text("ERROR: files 中同一文件出现多次且包含 create=true: " + paths.display(file) + "（请合并到同一项）");
            }
            List<ExactEditBatch.Edit> combined = new ArrayList<>(existing.edits().size() + spec.edits().size());
            combined.addAll(existing.edits());
            combined.addAll(spec.edits());
            mergedSpecs.set(existingIdx, new FileSpec(existing.rawPath(), List.copyOf(combined), false, null));
        }
        EditTransaction transaction = new EditTransaction();
        Map<Path, StagedFile> staged = new LinkedHashMap<>();
        for (FileSpec spec : mergedSpecs) {
            String error = stageFileSpec(transaction, staged, spec);
            if (error != null) {
                return ToolResult.text(error);
            }
        }
        List<StagedFile> items = List.copyOf(staged.values());
        List<Path> targetFiles = items.stream().map(StagedFile::file).toList();
        Object diagBaseline = PostEditDiagnostics.captureBaselineSafe(diagnostics, targetFiles);
        for (StagedFile item : items) {
            snapshots.beforeWrite(item.file());
        }
        for (StagedFile item : items) {
            if (!item.create()) {
                String guardError = checkObserved(item.file(), item.rawPath(), true);
                if (guardError != null) {
                    return ToolResult.text(guardError);
                }
            }
        }
        try {
            transaction.commit();
        } catch (IOException | RuntimeException e) {
            return ToolResult.text("ERROR: 原子提交失败（已自动回滚全部改动）: " + formatCommitFailure(e));
        }
        List<String> changedPaths = new ArrayList<>(items.size());
        List<String> summaries = new ArrayList<>(items.size());
        List<FastSyntaxDiagnostics.FileDelta> deltas = new ArrayList<>(items.size());
        List<ExactEditBatch.PreviewTarget> previewTargets = new ArrayList<>(items.size());
        List<String> oscillatingPaths = new ArrayList<>();
        for (StagedFile item : items) {
            snapshots.afterWrite(item.file());
            if (item.create()) {
                reads.observed(item.file());
            } else {
                reads.observedEdit(item.file(), item.applied().changes());
                if (oscillationTracker.recordEdit(item.file(), item.syntaxDelta().beforeText(),
                    item.applied().content())) {
                    oscillatingPaths.add(item.displayPath());
                }
                previewTargets.add(new ExactEditBatch.PreviewTarget(item.displayPath(), item.applied().content(),
                    item.applied().postEditRanges()));
            }
            changedPaths.add(item.displayPath());
            summaries.add("- " + item.summaryLine());
            deltas.add(item.syntaxDelta());
        }
        reads.noteWrite();
        String preview = ExactEditBatch.formatMultiFilePostEditPreview(previewTargets);
        String baseResult = "已原子提交 " + items.size() + " 个文件：\n" + String.join("\n", summaries)
            + (preview.isEmpty() ? "" : "\n" + preview);
        String finalResult = appendAllDiagnostics(baseResult, targetFiles, deltas, diagBaseline);
        finalResult = appendOscillationWarnings(finalResult, oscillatingPaths);
        return new ToolResult(finalResult, List.copyOf(changedPaths), List.of());
    }

    private String stageFileSpec(EditTransaction transaction, Map<Path, StagedFile> staged, FileSpec spec) {
        Path file;
        try {
            file = resolveTarget(spec.rawPath());
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        Path normalized = file.toAbsolutePath().normalize();
        if (staged.containsKey(normalized)) {
            return "ERROR: files 中同一文件出现多次: " + paths.display(file) + "（请合并到同一项的 edits 数组中）";
        }
        String display = paths.display(file);
        if (spec.create()) {
            return stageNewFile(transaction, staged, normalized, file, spec, display);
        }
        return stageEditedFile(transaction, staged, normalized, file, spec, display);
    }

    private String stageNewFile(EditTransaction transaction, Map<Path, StagedFile> staged, Path normalized, Path file,
        FileSpec spec, String display) {
        if (file.getParent() == null) {
            return "ERROR: 非法路径: " + spec.rawPath();
        }
        if (Files.exists(file)) {
            return "ERROR: 文件已存在: " + spec.rawPath() + "（修改已有文件请省略 create: true 并使用 edits）";
        }
        byte[] payload = spec.content().getBytes(StandardCharsets.UTF_8);
        transaction.stageNewEncodedContent(file, spec.content(), payload);
        String summary = "新建 " + display + "（" + payload.length + " 字节，" + (int)spec.content().lines().count() + " 行）";
        FastSyntaxDiagnostics.FileDelta delta =
            new FastSyntaxDiagnostics.FileDelta(file, display, null, spec.content());
        staged.put(normalized, new StagedFile(file, spec.rawPath(), display, true, summary, null, delta));
        return null;
    }

    private String stageEditedFile(EditTransaction transaction, Map<Path, StagedFile> staged, Path normalized,
        Path file, FileSpec spec, String display) {
        if (!Files.exists(file)) {
            return "ERROR: 文件不存在: " + spec.rawPath() + WorkspacePathSuggester.formatHint(paths, spec.rawPath(), true);
        }
        if (!Files.isRegularFile(file)) {
            return "ERROR: 不是普通文件: " + spec.rawPath();
        }
        String guardError = checkObserved(file, spec.rawPath(), true);
        if (guardError != null) {
            return guardError;
        }
        EditableText.RawDecoded rawDecoded = null;
        try {
            rawDecoded = EditableText.readRawAndDecodeForReplacement(file, spec.rawPath());
            ExactEditBatch.Applied applied =
                ExactEditBatch.apply(rawDecoded.decoded().text(), spec.edits(), spec.rawPath());
            byte[] encoded = rawDecoded.decoded().encode(applied.content());
            transaction.stageEncodedContent(file, applied.content(), encoded, rawDecoded.rawBytes());
            String summary = formatSingleEditSummary(display, applied);
            FastSyntaxDiagnostics.FileDelta delta =
                new FastSyntaxDiagnostics.FileDelta(file, display, rawDecoded.decoded().text(), applied.content());
            staged.put(normalized, new StagedFile(file, spec.rawPath(), display, false, summary, applied, delta));
            return null;
        } catch (IllegalArgumentException e) {
            reads.invalidateDeliveredView(file);
            int lineCount = rawDecoded == null ? -1 : countLines(rawDecoded.decoded().text());
            return formatMatchFailure(spec.rawPath(), e.getMessage(), lineCount);
        } catch (IOException e) {
            return "ERROR: 读取 " + spec.rawPath() + " 失败: " + e.getMessage();
        }
    }

    private String appendAllDiagnostics(String baseResult, List<Path> files,
        List<FastSyntaxDiagnostics.FileDelta> deltas, Object diagBaseline) {
        return FastSyntaxDiagnostics.appendWithPostEdit(baseResult, diagnostics, files, deltas, diagBaseline);
    }

    private static String formatSingleEditSummary(String displayPath, ExactEditBatch.Applied applied) {
        int lineDelta = applied.newLines() - applied.oldLines();
        String shiftNote = lineDelta == 0 ? "" : "（下游行号偏移 " + (lineDelta > 0 ? "+" + lineDelta : lineDelta) + "）";
        String note = applied.tolerantMatches() > 0 ? "，含 " + applied.tolerantMatches() + " 处缩进/行尾空白自动对齐" : "";
        String rangeNote = applied.lineRanges().isEmpty() ? "" : "，行段 " + String.join(", ", applied.lineRanges());
        return "已修改 " + displayPath + "：替换 " + applied.count() + " 处（" + applied.oldLines() + " 行 → "
            + applied.newLines() + " 行" + rangeNote + note + "）" + shiftNote;
    }

    private static String appendOscillationWarnings(String result, List<String> oscillatingPaths) {
        if (oscillatingPaths.isEmpty()) {
            return result;
        }
        StringBuilder out = new StringBuilder(result);
        for (String path : oscillatingPaths) {
            out.append('\n').append(EditOscillationTracker.formatWarning(path));
        }
        return out.toString();
    }

    private static String formatMatchFailure(String filePrefix, String rawMessage, int fileLineCount) {
        String message = String.valueOf(rawMessage);
        String prefix = filePrefix == null || filePrefix.isBlank() ? "" : "[" + filePrefix + "] ";
        String hint = "";
        if (message.contains("匹配") || message.contains("未找到")) {
            if (fileLineCount > SMALL_FILE_WRITE_HINT_MAX_LINES) {
                hint = "\n提示：该文件共 " + fileLineCount + " 行，请先用 read_file 查看目标附近精确原文后再重试 edit_file，切勿猜原文。";
            } else if (fileLineCount >= 0) {
                hint = "\n提示：同一处 old_string 连续匹配失败时，可先 read_file 核对精确原文，或对小文件改用 write_file 写完整文件。";
            } else {
                hint = "\n提示：请先用 read_file 核对精确原文后再重试 edit_file。";
            }
        }
        return "ERROR: " + prefix + message + hint;
    }

    private static int countLines(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int lines = 0;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\r') {
                lines++;
                if (i + 1 < len && text.charAt(i + 1) == '\n') {
                    i++;
                }
            } else if (c == '\n') {
                lines++;
            }
        }
        char last = text.charAt(len - 1);
        if (last != '\n' && last != '\r') {
            lines++;
        }
        return lines;
    }

    private static String formatCommitFailure(Throwable failure) {
        StringBuilder message = new StringBuilder();
        message.append(failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage());
        Throwable[] suppressed = failure.getSuppressed();
        if (suppressed != null && suppressed.length > 0) {
            message.append("（回滚异常: ");
            for (int i = 0; i < suppressed.length; i++) {
                if (i > 0) {
                    message.append("; ");
                }
                Throwable err = suppressed[i];
                message.append(err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage());
            }
            message.append('）');
        }
        return message.toString();
    }

    @Override
    public String changedPath(ToolCall call) {
        return ToolSupport.changedWorkspacePath(paths, call);
    }
}
