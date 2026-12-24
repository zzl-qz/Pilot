package com.pilot.core.tool.file;

import com.pilot.core.edit.AnchoredEditOperation;
import com.pilot.core.edit.AnchoredPatch;
import com.pilot.core.edit.EditAction;
import com.pilot.core.edit.EditTransaction;
import com.pilot.core.edit.LineAnchor;
import com.pilot.core.edit.TransactionJournal;
import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ReadGuard.LineChange;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;
import com.pilot.kit.util.Copies;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 基于行指纹锚点的单文件/跨文件原子编辑工具：全量校验后一次原子落盘，失败自动全量回滚
 */
@Slf4j
@ToolMeta(name = ToolNames.ANCHORED_EDIT, description = "使用 line:xx 行指纹锚点执行单文件或跨文件原子编辑；锚点失配会返回最新行指纹窗口，任意文件失败自动回滚。")
public class AnchoredEditTool extends BoundTool<AnchoredEditTool.Args> implements WritesFiles {

    public static final String NAME = ToolNames.ANCHORED_EDIT;

    /**
     * 单条锚点编辑步骤
     */
    public record EditStep(
            @Param(desc = "编辑动作：replace、insert_after 或 delete", enumValues = {"replace", "insert_after", "delete"}) String action,
            @Param(name = "start_anchor", desc = "起始行指纹锚点，格式 line:xx，例如 42:a7") String startAnchor,
            @Param(required = false, name = "end_anchor", desc = "可选结束行指纹锚点，单行编辑可省略") String endAnchor,
            @Param(required = false, strip = false, desc = "replace 或 insert_after 写入的新代码内容") String content) {
    }

    /**
     * 单个文件的补丁集合
     */
    public record FilePatch(
            @Param(desc = "工作区内的相对文件路径") String path,
            @Param(desc = "该文件内互不重叠的锚点编辑步骤列表") List<EditStep> operations) {
    }

    /**
     * {@code anchored_edit} 工具参数
     */
    public record Args(
            @Param(desc = "要在同一事务中原子提交的一个或多个文件补丁") List<FilePatch> files) {
    }

    private final PathValidator pathValidator; // 工作区路径校验器
    private final SnapshotSink snapshots; // 写前写后快照接收器
    private final ReadGuard readGuard; // 先读后改与新鲜度守卫
    private final PostEditDiagnostics diagnostics; // 写后内联诊断钩子

    public AnchoredEditTool(PathValidator pathValidator, SnapshotSink snapshots, ReadGuard readGuard,
                            PostEditDiagnostics diagnostics) {
        super(Args.class);
        this.pathValidator = Checks.isNotNull(pathValidator, "pathValidator 不能为空");
        this.snapshots = snapshots == null ? SnapshotSink.none() : snapshots;
        this.readGuard = readGuard == null ? ReadGuard.allowAll() : readGuard;
        this.diagnostics = diagnostics == null ? PostEditDiagnostics.none() : diagnostics;
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    /** 校验非空文件列表并执行跨文件原子事务，任何异常转成可读错误文本返回给模型 */
    @Override
    protected ToolResult executeResult(Args args) {
        if (args.files() == null || args.files().isEmpty()) {
            return ToolResult.text("ERROR: files list is empty: expected at least one FilePatch");
        }
        try {
            return commitTransaction(args.files());
        } catch (IOException | RuntimeException failure) {
            log.warn("anchored_edit 执行失败", failure);
            return ToolResult.text("ERROR: " + formatFailureMessage(failure));
        }
    }

    /** 拼接主异常和挂在 suppressed 里的回滚异常，避免回滚失败信息被吞掉 */
    private static String formatFailureMessage(Throwable failure) {
        String base = failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
        Throwable[] suppressed = failure.getSuppressed();
        if (suppressed == null || suppressed.length == 0) return base;
        StringBuilder message = new StringBuilder(base).append(" (rollback errors: ");
        for (int i = 0; i < suppressed.length; i++) {
            if (i > 0) message.append("; ");
            Throwable err = suppressed[i];
            message.append(err.getMessage() == null ? err.getClass().getSimpleName() : err.getMessage());
        }
        return message.append(')').toString();
    }

    @Override
    public String approvalDescription(Map<String, Object> args) {
        List<String> targets = writtenPaths(args);
        if (targets.isEmpty()) {
            return null;
        }
        return "跨文件锚点编辑（" + targets.size() + " 个文件）：" + String.join(", ", targets);
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        List<String> targets = writtenPaths(args);
        return targets.isEmpty() ? Map.of() : Map.of("targets", String.join(",", targets));
    }

    /** 事务主流程：先全量暂存校验 -> 采诊断基线和写前快照 -> 落盘前二次复核新鲜度 -> 原子提交并追加诊断 */
    private ToolResult commitTransaction(List<FilePatch> patches) throws IOException {
        EditTransaction transaction = new EditTransaction();
        Map<Path, List<LineChange>> changes = stageAllPatches(transaction, patches);
        List<Path> resolvedFiles = List.copyOf(changes.keySet());
        Object baseline = PostEditDiagnostics.captureBaselineSafe(diagnostics, resolvedFiles);
        for (Path file : resolvedFiles) {
            snapshots.beforeWrite(file);
        }

        // 所有文件完成诊断基线和快照后再统一复核，避免并发期间被外部修改
        for (Path file : resolvedFiles) {
            ensureFileObservedAndFresh(file, pathValidator.display(file));
        }

        TransactionJournal journal = transaction.commit();
        List<String> changedPaths = recordCommitEffects(journal.modifiedFiles(), changes);
        String baseMessage = "Committed transaction " + journal.transactionId() + " across " + changedPaths.size()
                + " file(s): " + String.join(", ", changedPaths);
        String finalMessage = PostEditDiagnostics.appendDiagnosticsSafe(
                baseMessage, diagnostics, journal.modifiedFiles(), baseline);
        return new ToolResult(finalMessage, changedPaths, List.of());
    }

    /** 逐个校验目标路径不重复且已读新鲜，并在内存中暂存所有文件的新内容 */
    private Map<Path, List<LineChange>> stageAllPatches(EditTransaction transaction, List<FilePatch> patches)
            throws IOException {
        Map<Path, List<LineChange>> changes = new LinkedHashMap<>();
        for (FilePatch patch : patches) {
            Path resolved = pathValidator.resolveWritable(patch.path());
            Checks.isTrue(!changes.containsKey(resolved),
                    "Duplicate target file \"" + patch.path() + "\" in anchored_edit batch: expected each file once per transaction");
            ensureFileObservedAndFresh(resolved, patch.path());
            changes.put(resolved, stageSingleFile(transaction, resolved, patch));
        }
        return changes;
    }

    /** 解析单个文件的锚点操作、核对涉及行已被读取过并在内存中生成编码后的新字节 */
    private List<LineChange> stageSingleFile(EditTransaction transaction, Path resolved, FilePatch patch)
            throws IOException {
        try {
            // 1. 解析锚点步骤并按行号排好序，交由 ReadGuard 确认要改的区间都读过
            List<AnchoredEditOperation> operations = parseOperations(patch.operations());
            List<LineChange> changes = operations.stream()
                    .map(AnchoredEditTool::lineChange)
                    .sorted(Comparator.comparingInt(LineChange::start))
                    .toList();
            String unseen = readGuard.checkEdit(resolved, changes);
            Checks.isTrue(unseen.isEmpty(), () -> new IllegalStateException(unseen));

            // 2. 按原编码解码、应用行指纹补丁，再按原编码编回字节暂存到事务中
            EditableText.DecodedText decoded = EditableText.readDecodedForReplacement(resolved, patch.path());
            String updatedText = AnchoredPatch.applyToContent(patch.path(), decoded.text(), operations);
            transaction.stageEncodedContent(resolved, updatedText, decoded.encode(updatedText));
            return changes;
        } catch (RuntimeException failure) {
            // 锚点失配时立即作废该文件的已交付视图，确保后续重读能拿到最新行指纹
            readGuard.invalidateDeliveredView(resolved);
            throw failure;
        }
    }

    /** 把单条锚点编辑换算成 ReadGuard 追踪用的行区间与行数净增减量 */
    private static LineChange lineChange(AnchoredEditOperation operation) {
        int start = operation.startAnchor().lineNumber();
        int end = operation.endAnchor().lineNumber();
        int removed = operation.action() == EditAction.INSERT_AFTER ? 0 : end - start + 1;
        int added = operation.action() == EditAction.DELETE_RANGE
                ? 0
                : Math.max(1, (int) operation.replacementText().lines().count());
        return new LineChange(start, end, added - removed);
    }

    /** 校验文件在本轮已经读过且磁盘上没有被外部悄悄改动 */
    private void ensureFileObservedAndFresh(Path resolved, String rawPath) {
        Checks.isTrue(readGuard.isObserved(resolved), () -> new IllegalStateException(
                "File \"" + rawPath + "\" was not read in this run: expected read_file or read_symbol before editing"));
        Checks.isTrue(readGuard.isFresh(resolved), () -> new IllegalStateException(
                "File \"" + rawPath + "\" changed on disk after last read: expected fresh read_file or read_symbol before editing"));
    }

    /** 事务落盘成功后同步写后快照与 ReadGuard 偏移，返回变更文件路径清单 */
    private List<String> recordCommitEffects(List<Path> modifiedFiles, Map<Path, List<LineChange>> changes) {
        List<String> displayPaths = new ArrayList<>(modifiedFiles.size());
        for (Path file : modifiedFiles) {
            snapshots.afterWrite(file);
            readGuard.observedEdit(file, changes.get(file));
            displayPaths.add(pathValidator.display(file));
        }
        readGuard.noteWrite();
        return displayPaths;
    }

    private static List<AnchoredEditOperation> parseOperations(List<EditStep> steps) {
        Checks.isTrue(steps != null && !steps.isEmpty(), "operations list is empty: expected at least one EditStep");
        List<AnchoredEditOperation> parsed = new ArrayList<>(steps.size());
        for (EditStep step : steps) {
            parsed.add(toOperation(step));
        }
        return parsed;
    }

    private static AnchoredEditOperation toOperation(EditStep step) {
        LineAnchor start = LineAnchor.parse(step.startAnchor());
        LineAnchor end = Texts.isBlank(step.endAnchor()) ? start : LineAnchor.parse(step.endAnchor());
        EditAction action = parseAction(step.action());
        return new AnchoredEditOperation(action, start, end, step.content());
    }

    private static EditAction parseAction(String rawAction) {
        String normalized = Copies.trimmed(rawAction).toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "replace" -> EditAction.REPLACE_RANGE;
            case "insert_after" -> EditAction.INSERT_AFTER;
            case "delete" -> EditAction.DELETE_RANGE;
            default -> throw new IllegalArgumentException(
                    "Action \"" + rawAction + "\" is invalid: expected one of replace, insert_after, delete");
        };
    }

    @Override
    public String changedPath(ToolCall call) {
        // 多文件规范变更路径统一经 ToolResult.changedPaths() 返回，避免重复记账
        return null;
    }

    @Override
    public List<String> writtenPaths(Map<String, Object> args) {
        if (args == null || !(args.get("files") instanceof List<?> rawFiles)) {
            return List.of();
        }
        List<String> paths = new ArrayList<>();
        for (Object item : rawFiles) {
            if (item instanceof Map<?, ?> map && map.get("path") instanceof String rawPath && !rawPath.isBlank()) {
                paths.add(rawPath.strip());
            }
        }
        return paths;
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        return writtenPaths(args).stream().anyMatch(path -> FileWriteTool.isSensitiveTarget(pathValidator, path));
    }
}
