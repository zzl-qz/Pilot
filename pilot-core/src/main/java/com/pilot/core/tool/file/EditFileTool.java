package com.pilot.core.tool.file;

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
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 精确文本替换与跨文件原子编辑工具：支持单文件替换、同文件多处 edits，以及基于 {@link EditTransaction}
 * 的跨文件原子批量修改/新建（任意文件或 hunk 失败整体回滚，零半改状态）
 */
public class EditFileTool extends EditFileOperation implements WritesFiles {

    static final int SMALL_FILE_WRITE_HINT_MAX_LINES = 150; // 提示可改用 write_file 的小文件行数阈值

    @Getter
    private static class StagedFile {

        private final Path file; // 目标文件绝对路径
        private final String rawPath; // 调用入参原始路径
        private final String displayPath; // 工作区展示路径
        private final boolean create; // 是否为新建文件
        private final String summaryLine; // 单文件改动摘要行
        private final ExactEditBatch.Applied applied; // 替换结果（新建文件为 null）
        private final FastSyntaxDiagnostics.FileDelta syntaxDelta; // 写前写后文本差集

        private StagedFile(Path file, String rawPath, String displayPath, boolean create, String summaryLine,
                           ExactEditBatch.Applied applied, FastSyntaxDiagnostics.FileDelta syntaxDelta) {
            this.file = file;
            this.rawPath = rawPath;
            this.displayPath = displayPath;
            this.create = create;
            this.summaryLine = summaryLine;
            this.applied = applied;
            this.syntaxDelta = syntaxDelta;
        }
    }

    private final SnapshotSink snapshots; // 写前写后快照接收器
    private final PostEditDiagnostics diagnostics; // 外部内联诊断钩子
    private final EditOscillationTracker oscillationTracker; // 反复拉锯编辑检测器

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
        this.snapshots = Checks.isNotNull(snapshots, "snapshots 不能为空");
        this.diagnostics = diagnostics == null ? PostEditDiagnostics.none() : diagnostics;
        this.oscillationTracker = oscillationTracker == null ? EditOscillationTracker.forGuard(reads) : oscillationTracker;
    }

    /** 单文件精确替换主流程：读盘解码并匹配替换 -> 采诊断基线和快照 -> 二次验新鲜度后原子落盘 */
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
                // 在内存里试完所有替换。哪怕只有最后一处没匹配上，前面的改动也不会写进文件。
                decoded = EditableText.readDecodedForReplacement(file, rawPath);
                applied = ExactEditBatch.apply(decoded.text(), edits, rawPath);
            } catch (IllegalArgumentException e) {
                reads.invalidateDeliveredView(file);
                int lineCount = decoded == null ? -1 : countLines(decoded.text());
                return formatMatchFailure(null, e.getMessage(), lineCount);
            }

            // 留一份修改前的报错和文件快照。做这两件事也要花时间，写回前再确认文件没被别人改过。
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

            // 对照前后两版，看看这次编辑有没有把刚改过的内容又改回去。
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

    /** 跨文件原子批量编辑：合并同文件项 -> 全量内存暂存 -> 采基线与写前快照 -> 统一事务提交 */
    @Override
    ToolResult editFiles(List<FileSpec> specs) {
        // 合并同一目标文件的连续替换项（create=true 禁止重复出现）
        List<FileSpec> mergedSpecs = new ArrayList<>(specs.size());
        Map<Path, Integer> indexByPath = new LinkedHashMap<>();
        for (FileSpec spec : specs) {
            Path file;
            try {
                file = resolveTarget(spec.getRawPath());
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
            if (existing.isCreate() || spec.isCreate()) {
                return ToolResult.text("ERROR: files 中同一文件出现多次且包含 create=true: " + paths.display(file) + "（请合并到同一项）");
            }
            List<ExactEditBatch.Edit> combined = new ArrayList<>(existing.getEdits().size() + spec.getEdits().size());
            combined.addAll(existing.getEdits());
            combined.addAll(spec.getEdits());
            mergedSpecs.set(existingIdx, new FileSpec(existing.getRawPath(), List.copyOf(combined), false, null));
        }

        // 在内存中完成全量暂存与校验
        EditTransaction transaction = new EditTransaction();
        Map<Path, StagedFile> staged = new LinkedHashMap<>();
        for (FileSpec spec : mergedSpecs) {
            String error = stageFileSpec(transaction, staged, spec);
            if (error != null) {
                return ToolResult.text(error);
            }
        }

        List<StagedFile> items = List.copyOf(staged.values());
        List<Path> targetFiles = items.stream().map(StagedFile::getFile).toList();
        Object diagBaseline = PostEditDiagnostics.captureBaselineSafe(diagnostics, targetFiles);
        for (StagedFile item : items) {
            snapshots.beforeWrite(item.getFile());
        }
        for (StagedFile item : items) {
            if (item.isCreate()) continue;
            String guardError = checkObserved(item.getFile(), item.getRawPath(), true);
            if (guardError != null) return ToolResult.text(guardError);
        }

        // 统一原子提交
        try {
            transaction.commit();
        } catch (IOException | RuntimeException e) {
            return ToolResult.text("ERROR: 原子提交失败（已自动回滚全部改动）: " + formatCommitFailure(e));
        }

        return finalizeCommittedBatch(items, targetFiles, diagBaseline);
    }

    /** 批量事务落盘成功后统一收尾：拍写后快照、同步 ReadGuard 偏移、生成预览与诊断并追加振荡提示 */
    private ToolResult finalizeCommittedBatch(List<StagedFile> items, List<Path> targetFiles, Object diagBaseline) {
        // 1. 逐个文件补齐写后快照、读守卫更新和振荡/预览采集
        List<String> changedPaths = new ArrayList<>(items.size());
        List<String> summaries = new ArrayList<>(items.size());
        List<FastSyntaxDiagnostics.FileDelta> deltas = new ArrayList<>(items.size());
        List<ExactEditBatch.PreviewTarget> previewTargets = new ArrayList<>(items.size());
        List<String> oscillatingPaths = new ArrayList<>();

        for (StagedFile item : items) {
            snapshots.afterWrite(item.getFile());
            if (item.isCreate()) {
                reads.observed(item.getFile());
            } else {
                recordCommittedEdit(item, oscillatingPaths, previewTargets);
            }
            changedPaths.add(item.getDisplayPath());
            summaries.add("- " + item.getSummaryLine());
            deltas.add(item.getSyntaxDelta());
        }
        reads.noteWrite();

        // 2. 拼出原子提交摘要、修改后行号预览、增量语法/LSP 诊断和振荡警告
        String preview = ExactEditBatch.formatMultiFilePostEditPreview(previewTargets);
        String baseResult = "已原子提交 " + items.size() + " 个文件：\n" + String.join("\n", summaries)
                + (preview.isEmpty() ? "" : "\n" + preview);
        String finalResult = appendAllDiagnostics(baseResult, targetFiles, deltas, diagBaseline);
        finalResult = appendOscillationWarnings(finalResult, oscillatingPaths);
        return new ToolResult(finalResult, List.copyOf(changedPaths), List.of());
    }

    private void recordCommittedEdit(StagedFile item, List<String> oscillatingPaths,
            List<ExactEditBatch.PreviewTarget> previewTargets) {
        reads.observedEdit(item.getFile(), item.getApplied().changes());
        if (oscillationTracker.recordEdit(
                item.getFile(), item.getSyntaxDelta().beforeText(), item.getApplied().content())) {
            oscillatingPaths.add(item.getDisplayPath());
        }
        previewTargets.add(new ExactEditBatch.PreviewTarget(
                item.getDisplayPath(), item.getApplied().content(), item.getApplied().postEditRanges()));
    }

    /** 校验单个 FileSpec 的路径合法性与不重复性，再分发给新建或编辑暂存 */
    private String stageFileSpec(EditTransaction transaction, Map<Path, StagedFile> staged, FileSpec spec) {
        // 解析并规范化路径，拦住同批内重复文件后按 create/edit 分派
        Path file;
        try {
            file = resolveTarget(spec.getRawPath());
        } catch (RuntimeException e) {
            return "ERROR: " + e.getMessage();
        }
        Path normalized = file.toAbsolutePath().normalize();
        if (staged.containsKey(normalized)) {
            return "ERROR: files 中同一文件出现多次: " + paths.display(file) + "（请合并到同一项的 edits 数组中）";
        }
        String display = paths.display(file);
        if (spec.isCreate()) {
            return stageNewFile(transaction, staged, normalized, file, spec, display);
        }
        return stageEditedFile(transaction, staged, normalized, file, spec, display);
    }

    /** 暂存批量中的原子新建文件（目标已存在时拒绝覆盖） */
    private String stageNewFile(EditTransaction transaction, Map<Path, StagedFile> staged, Path normalized, Path file,
                                FileSpec spec, String display) {
        if (file.getParent() == null) {
            return "ERROR: 非法路径: " + spec.getRawPath();
        }
        if (Files.exists(file)) {
            return "ERROR: 文件已存在: " + spec.getRawPath() + "（修改已有文件请省略 create: true 并使用 edits）";
        }
        byte[] payload = spec.getContent().getBytes(StandardCharsets.UTF_8);
        transaction.stageNewEncodedContent(file, spec.getContent(), payload);
        String summary = "新建 " + display + "（" + payload.length + " 字节，" + (int) spec.getContent().lines().count() + " 行）";
        FastSyntaxDiagnostics.FileDelta delta = new FastSyntaxDiagnostics.FileDelta(file, display, null, spec.getContent());
        staged.put(normalized, new StagedFile(file, spec.getRawPath(), display, true, summary, null, delta));
        return null;
    }

    /** 暂存批量中的已有文件修改：验存在与新鲜度 -> 解码并应用 edits -> 按原编码暂存原始与新字节 */
    private String stageEditedFile(EditTransaction transaction, Map<Path, StagedFile> staged, Path normalized,
                                   Path file, FileSpec spec, String display) {
        // 1. 先检查文件存在、是普通文件且没有被外部修改
        if (!Files.exists(file)) {
            return "ERROR: 文件不存在: " + spec.getRawPath() + WorkspacePathSuggester.formatHint(paths, spec.getRawPath(), true);
        }
        if (!Files.isRegularFile(file)) {
            return "ERROR: 不是普通文件: " + spec.getRawPath();
        }
        String guardError = checkObserved(file, spec.getRawPath(), true);
        if (guardError != null) {
            return guardError;
        }

        // 2. 在内存里完成解码、匹配替换和重新编码，并连同原始字节暂存给事务做乐观并发校验与回滚
        EditableText.RawDecoded rawDecoded = null;
        try {
            rawDecoded = EditableText.readRawAndDecodeForReplacement(file, spec.getRawPath());
            EditableText.DecodedText decoded = rawDecoded.getDecoded();
            ExactEditBatch.Applied applied = ExactEditBatch.apply(decoded.text(), spec.getEdits(), spec.getRawPath());
            byte[] encoded = decoded.encode(applied.content());
            transaction.stageEncodedContent(file, applied.content(), encoded, rawDecoded.getRawBytes());
            String summary = formatSingleEditSummary(display, applied);
            FastSyntaxDiagnostics.FileDelta delta = new FastSyntaxDiagnostics.FileDelta(
                    file, display, decoded.text(), applied.content());
            staged.put(normalized, new StagedFile(file, spec.getRawPath(), display, false, summary, applied, delta));
            return null;
        } catch (IllegalArgumentException e) {
            // 匹配失败立即作废缓存视图，引导模型重新 read_file 核对最新原文
            reads.invalidateDeliveredView(file);
            int lineCount = rawDecoded == null ? -1 : countLines(rawDecoded.getDecoded().text());
            return formatMatchFailure(spec.getRawPath(), e.getMessage(), lineCount);
        } catch (IOException e) {
            return "ERROR: 读取 " + spec.getRawPath() + " 失败: " + e.getMessage();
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
        if (!message.contains("匹配") && !message.contains("未找到")) return "ERROR: " + prefix + message;
        String hint;
        if (fileLineCount > SMALL_FILE_WRITE_HINT_MAX_LINES) {
            hint = "\n提示：该文件共 " + fileLineCount + " 行，请先用 read_file 查看目标附近精确原文后再重试 edit_file，切勿猜原文。";
        } else if (fileLineCount >= 0) {
            hint = "\n提示：同一处 old_string 连续匹配失败时，可先 read_file 核对精确原文，或对小文件改用 write_file 写完整文件。";
        } else {
            hint = "\n提示：请先用 read_file 核对精确原文后再重试 edit_file。";
        }
        return "ERROR: " + prefix + message + hint;
    }

    /** 精确统计文本行数（兼容 LF / CRLF / CR），用来决定匹配失败时提示重读还是提示改用 write_file */
    private static int countLines(String text) {
        if (text == null || text.isEmpty()) return 0;

        // 把 \r\n 合算作 1 个换行，末行没有换行符时补计 1 行
        int lines = 0;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\r' && i + 1 < len && text.charAt(i + 1) == '\n') {
                lines++;
                i++;
            } else if (c == '\r' || c == '\n') {
                lines++;
            }
        }
        char last = text.charAt(len - 1);
        if (last != '\n' && last != '\r') lines++;
        return lines;
    }

    private static String formatCommitFailure(Throwable failure) {
        String base = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        Throwable[] suppressed = failure.getSuppressed();
        if (suppressed == null || suppressed.length == 0) return base;
        StringBuilder message = new StringBuilder(base).append("（回滚异常: ");
        for (int i = 0; i < suppressed.length; i++) {
            if (i > 0) message.append("; ");
            Throwable err = suppressed[i];
            message.append(err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage());
        }
        return message.append('）').toString();
    }

    @Override
    public String changedPath(ToolCall call) {
        return ToolSupport.changedWorkspacePath(paths, call);
    }
}
