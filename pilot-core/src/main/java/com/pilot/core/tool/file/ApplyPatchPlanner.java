package com.pilot.core.tool.file;

import com.pilot.core.tool.file.ApplyPatchHunkApplier.PatchedText;
import com.pilot.core.tool.file.PatchParser.Hunk;
import com.pilot.core.tool.file.PatchParser.Kind;
import com.pilot.core.tool.file.PatchParser.Line;
import com.pilot.core.tool.file.PatchParser.Operation;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ReadGuard.LineChange;
import com.pilot.core.tool.runtime.ReadGuard.LineRange;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 补丁内存规划器：合并同文件更新段、执行路径与读写新鲜度守卫、校验占位注释并在内存中预计算全部文件载荷
 */
class ApplyPatchPlanner {

    private final PathValidator paths; // 工作区路径边界校验器
    private final ReadGuard reads; // 读前观察与外部修改新鲜度守卫

    ApplyPatchPlanner(PathValidator paths, ReadGuard reads) {
        this.paths = paths;
        this.reads = reads;
    }

    /** 把解析好的补丁操作列表在内存中全部规划完成：合并同文件更新、去重路径并预计算每步落盘字节 */
    List<PlannedStep> plan(List<Operation> rawOperations) throws IOException {
        // 先把同一文件的多个 Update File 段落合并，再逐个校验目标路径唯一性并生成执行步骤
        List<Operation> operations = mergeDuplicateUpdates(rawOperations);
        Set<Path> seen = new HashSet<>();
        List<PlannedStep> plan = new ArrayList<>();
        for (Operation op : operations) {
            Path file = paths.resolveWritable(op.path());
            String shown = paths.display(file);
            Checks.isTrue(seen.add(file), () -> new PatchException("同一文件在补丁中出现多次：" + shown));
            switch (op.kind()) {
                case ADD -> plan.add(planAdd(op, file, shown));
                case DELETE -> plan.add(planDelete(file, shown));
                case UPDATE -> plan.add(planAndTrackUpdate(op, file, shown, seen));
                default -> throw new IllegalStateException("不支持的补丁操作类型：" + op.kind());
            }
        }
        return plan;
    }

    /** 规划更新步骤；若带有 Move to 重命名目标，一并把新路径登记到 seen 防止同批撞名 */
    private PlannedStep planAndTrackUpdate(Operation op, Path file, String shown, Set<Path> seen) throws IOException {
        PlannedStep update = planUpdate(op, file, shown);
        if (update.getTarget() == null) return update;
        boolean fresh = seen.add(update.getTarget());
        Checks.isTrue(fresh,
                () -> new PatchException("同一文件在补丁中出现多次：" + paths.display(update.getTarget())));
        return update;
    }

    /** 规划新增文件：禁止覆写已存在文件，并拦截“// 省略其余代码”类懒惰占位符 */
    private PlannedStep planAdd(Operation op, Path file, String shown) {
        Checks.isTrue(!Files.exists(file), () -> new PatchException("文件已存在: " + shown + "，修改请用 Update File"));
        String placeholder = OmissionPlaceholderGuard.findPlaceholderLine(op.addLines(), List.of());
        Checks.isTrue(placeholder == null,
                () -> new PatchException(OmissionPlaceholderGuard.formatError(shown, placeholder)));
        String content = String.join("\n", op.addLines()) + (op.addLines().isEmpty() ? "" : "\n");
        FastSyntaxDiagnostics.FileDelta delta = new FastSyntaxDiagnostics.FileDelta(file, shown, null, content);
        PatchPayload payload =
                new PatchPayload(null, content.getBytes(StandardCharsets.UTF_8), List.of(), List.of(), delta);
        return new PlannedStep(Kind.ADD, file, null, "新增 " + shown + "（" + op.addLines().size() + " 行）",
                List.of(shown), payload);
    }

    /** 规划删除文件：确认存在、已读且未改，同时备份原始字节供失败回滚恢复 */
    private PlannedStep planDelete(Path file, String shown) throws IOException {
        requireExistingFile(file, shown);
        requireObservedForDelete(file, shown);
        PatchPayload payload = new PatchPayload(Files.readAllBytes(file), null, List.of(), List.of(), null);
        return new PlannedStep(Kind.DELETE, file, null, "删除 " + shown, List.of(shown), payload);
    }

    /**
     * 合并同一补丁中针对同一文件的多个 Update File 段落，避免因模型分段写补丁而整批拒绝
     */
    private List<Operation> mergeDuplicateUpdates(List<Operation> rawOperations) {
        // 用 updateIndexByFile 记录同文件首次出现的位置；非 UPDATE（ADD/DELETE）不允许和任何同文件操作混用
        List<Operation> merged = new ArrayList<>(rawOperations.size());
        Map<Path, Integer> updateIndexByFile = new HashMap<>();
        Set<Path> nonUpdateFiles = new HashSet<>();
        for (Operation op : rawOperations) {
            Path file = paths.resolveWritable(op.path());
            String shown = paths.display(file);
            if (op.kind() != Kind.UPDATE) {
                Checks.isTrue(!updateIndexByFile.containsKey(file) && nonUpdateFiles.add(file),
                        () -> new PatchException("同一文件在补丁中出现多次：" + shown));
                merged.add(op);
                continue;
            }
            Checks.isTrue(!nonUpdateFiles.contains(file), () -> new PatchException("同一文件在补丁中出现多次：" + shown));
            Integer existingIdx = updateIndexByFile.get(file);
            if (existingIdx == null) {
                updateIndexByFile.put(file, merged.size());
                merged.add(op);
                continue;
            }

            // 同文件再次出现 Update File 时，拼接 hunk 列表并核对 Move to 目标不冲突
            Operation prev = merged.get(existingIdx);
            String moveTo = mergeMoveTo(prev.moveTo(), op.moveTo(), shown);
            List<Hunk> combinedHunks = new ArrayList<>(prev.hunks().size() + op.hunks().size());
            combinedHunks.addAll(prev.hunks());
            combinedHunks.addAll(op.hunks());
            merged.set(existingIdx,
                    new Operation(Kind.UPDATE, prev.path(), moveTo, List.of(), List.copyOf(combinedHunks)));
        }
        return merged;
    }

    /** 合并同文件多次 Update 的重命名目标：只给了一个就沿用它，两个都给了则必须解析到同一路径 */
    private String mergeMoveTo(String first, String second, String shown) {
        // 有一侧为空直接取另一侧，两侧都非空时按真实可写路径比对防目标冲突
        boolean hasFirst = first != null && !first.isBlank();
        boolean hasSecond = second != null && !second.isBlank();
        if (!hasFirst) {
            return hasSecond ? second : null;
        }
        if (!hasSecond) {
            return first;
        }
        Path firstPath = paths.resolveWritable(first);
        Path secondPath = paths.resolveWritable(second);
        Checks.isTrue(firstPath.equals(secondPath),
                () -> new PatchException("同一文件在补丁中出现多次且指定了冲突的重命名目标：" + shown));
        return first;
    }

    private PlannedStep planUpdate(Operation op, Path file, String shown) throws IOException {
        requireExistingFile(file, shown);
        try {
            return planUpdateExisting(op, file, shown);
        } catch (PatchException e) {
            throw e.withFile(file, shown);
        }
    }

    private PlannedStep planUpdateExisting(Operation op, Path file, String shown) throws IOException {
        // 1. 校验读前新鲜度并拦截懒惰省略占位注释
        checkObservedForUpdate(op, file, shown);
        for (int i = 0; i < op.hunks().size(); i++) {
            Hunk hunk = op.hunks().get(i);
            List<String> addedLines =
                    hunk.ordered().stream().filter(line -> line.mark() == '+').map(Line::text).toList();
            String placeholder = OmissionPlaceholderGuard.findPlaceholderLine(addedLines, hunk.oldLines());
            int hunkNumber = i + 1;
            Checks.isTrue(placeholder == null, () -> new PatchException(
                    OmissionPlaceholderGuard.formatError(shown + " 的 hunk " + hunkNumber, placeholder)));
        }

        // 2. 解码原文件并在内存中应用所有 hunk，失败时刷新 ReadGuard 视图以便立即重读
        byte[] originalBytes = EditableText.readBytesForPatch(file, shown);
        EditableText.DecodedText decoded = EditableText.decode(originalBytes);
        PatchedText updated;
        try {
            updated = ApplyPatchHunkApplier.applyHunks(decoded.text(), op.hunks(), shown);
        } catch (PatchException e) {
            reads.invalidateDeliveredView(file);
            throw e;
        }

        // 3. 校验可选重命名目标与有效改动，封装落盘载荷与摘要
        Path target = resolveRenameTarget(op.moveTo(), file);
        String targetShown = target.equals(file) ? shown : paths.display(target);
        boolean moved = !target.equals(file);
        Checks.isTrue(moved || !updated.getText().equals(decoded.text()), () -> new PatchException(
                shown + " 的补丁未产生任何实际改动（所有 hunk 修改前后内容完全相同）。请先确认目标修改是否已生效（可用 git_diff 核对），或检查 +/- 行是否漏写变更内容"));
        List<String> changed = moved ? List.of(shown, targetShown) : List.of(shown);
        String rangeNote = updated.lineRanges().isEmpty() ? "" : "，" + String.join(", ", updated.lineRanges());
        String summary = (moved ? "重命名 " + shown + " → " + targetShown : "修改 " + shown) + "（+"
                + updated.getAdded() + " -" + updated.getRemoved() + rangeNote + "）";
        FastSyntaxDiagnostics.FileDelta delta =
                new FastSyntaxDiagnostics.FileDelta(target, targetShown, decoded.text(), updated.getText());
        PatchPayload payload = new PatchPayload(originalBytes, decoded.encode(updated.getText()), updated.getChanges(),
                updated.getPostEditRanges(), delta);
        return new PlannedStep(Kind.UPDATE, file, moved ? target : null, summary, changed, payload);
    }

    private Path resolveRenameTarget(String moveTo, Path file) {
        if (moveTo == null || moveTo.isBlank()) return file;
        Path resolvedTarget = paths.resolveWritable(moveTo);
        String resolvedShown = paths.display(resolvedTarget);
        Checks.isTrue(resolvedTarget.equals(file) || !Files.exists(resolvedTarget),
                () -> new PatchException("重命名目标已存在: " + resolvedShown));
        return resolvedTarget;
    }

    private void requireExistingFile(Path file, String shown) {
        Checks.isTrue(Files.exists(file),
                () -> new PatchException("文件不存在: " + shown + WorkspacePathSuggester.formatHint(paths, shown, true)));
        Checks.isTrue(Files.isRegularFile(file), () -> new PatchException("不是普通文件: " + shown));
    }

    /** 校验更新前的读观察约束：已读过必须核对新鲜度，没读过时只放行自带上下文锚点或纯重命名，禁止盲追加 */
    private void checkObservedForUpdate(Operation op, Path file, String shown) {
        if (reads.isObservedForTargetedEdit(file)) {
            Checks.isTrue(reads.isFresh(file),
                    () -> new PatchException("文件 " + shown + " 自上次读取后已被外部修改，请先 read_file 查看最新内容"));
            return;
        }
        boolean hasAnchoredContent = op.hunks().stream()
                .anyMatch(h -> !h.oldLines().isEmpty() || (h.header() != null && !h.header().isBlank()));
        boolean pureMove = op.hunks().isEmpty() && op.moveTo() != null && !op.moveTo().isBlank();
        Checks.isTrue(hasAnchoredContent || pureMove,
                () -> new PatchException("本次运行尚未读取过 " + shown + "，无法在无原文上下文时盲目追加。请先 read_file 查看当前内容"));
    }

    private void requireObservedForDelete(Path file, String shown) {
        if (!reads.isObserved(file) && ReadGuard.isExemptFromReadBeforeDelete(file)) {
            return;
        }
        Checks.isTrue(reads.isObserved(file),
                () -> new PatchException("本次运行尚未读取过 " + shown + "，无法确认原文。先 read_file 查看当前内容"));
        Checks.isTrue(reads.isFresh(file),
                () -> new PatchException("文件 " + shown + " 自上次读取后已被外部修改，请先 read_file 查看最新内容"));
    }

    @Getter
    static class PatchException extends RuntimeException {

        private final Path failedFile; // 失败涉及的工作区文件（用于统计连续补丁失败）
        private final String displayPath; // 失败文件展示路径
        private final Integer hintLine; // 失配或歧义对应的 1-based 建议定位行号

        PatchException(String message) {
            this(message, null, null, null);
        }

        PatchException(String message, Integer hintLine) {
            this(message, null, null, hintLine);
        }

        PatchException(String message, Path failedFile, String displayPath, Integer hintLine) {
            super(message);
            this.failedFile = failedFile;
            this.displayPath = displayPath;
            this.hintLine = hintLine;
        }

        PatchException withFile(Path file, String shown) {
            if (this.failedFile != null) {
                return this;
            }
            return new PatchException(getMessage(), file, shown, this.hintLine);
        }
    }

    @Getter
    static class PatchPayload {

        private final byte[] originalBytes; // 修改/删除前的原始文件字节（用于并发写冲突校验与回滚）
        private final byte[] encodedBytes; // 编码后的目标文件字节
        private final List<LineChange> changes; // 行变更记录
        private final List<LineRange> postEditRanges; // 修改后预览行段
        private final FastSyntaxDiagnostics.FileDelta syntaxDelta; // 快速语法增量诊断载荷

        PatchPayload(byte[] originalBytes, byte[] encodedBytes, List<LineChange> changes,
                List<LineRange> postEditRanges, FastSyntaxDiagnostics.FileDelta syntaxDelta) {
            this.originalBytes = originalBytes;
            this.encodedBytes = encodedBytes;
            this.changes = changes;
            this.postEditRanges = postEditRanges;
            this.syntaxDelta = syntaxDelta;
        }
    }

    @Getter
    static class PlannedStep {

        private final Kind kind; // 文件操作类型（ADD / DELETE / UPDATE）
        private final Path file; // 源文件路径
        private final Path target; // 重命名目标路径（未重命名时为 null）
        private final String summary; // 单文件摘要文本
        private final List<String> changed; // 受影响的展示路径列表
        private final PatchPayload payload; // 预计算的读写载荷

        PlannedStep(Kind kind, Path file, Path target, String summary, List<String> changed, PatchPayload payload) {
            this.kind = kind;
            this.file = file;
            this.target = target;
            this.summary = summary;
            this.changed = changed;
            this.payload = payload;
        }
    }
}
