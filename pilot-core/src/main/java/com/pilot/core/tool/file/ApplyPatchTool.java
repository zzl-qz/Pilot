package com.pilot.core.tool.file;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

import com.pilot.core.message.ToolCall;
import com.pilot.core.message.ToolNames;
import com.pilot.core.tool.BoundTool;
import com.pilot.core.tool.SnapshotSink;
import com.pilot.core.tool.ToolPaths;
import com.pilot.core.tool.ToolResult;
import com.pilot.core.tool.UnifiedDiffAdapter;
import com.pilot.core.tool.WritesFiles;
import com.pilot.core.tool.file.PatchParser.Hunk;
import com.pilot.core.tool.file.PatchParser.Kind;
import com.pilot.core.tool.file.PatchParser.Line;
import com.pilot.core.tool.file.PatchParser.Operation;
import com.pilot.core.tool.runtime.EditOscillationTracker;
import com.pilot.core.tool.runtime.ReadGuard;
import com.pilot.core.tool.runtime.ReadGuard.LineChange;
import com.pilot.core.tool.runtime.ReadGuard.LineRange;
import com.pilot.core.util.FileTrees;
import com.pilot.core.util.Texts;
import com.pilot.core.workspace.PathValidator;
import com.pilot.kit.schema.Param;
import com.pilot.kit.tool.ToolMeta;
import com.pilot.kit.util.Checks;

/**
 * 跨文件补丁：一次提交多个文件的新增、修改、删除与重命名。
 *
 * <p>格式与主流编码模型训练时见过的 apply_patch 一致：
 * <pre>
 * *** Begin Patch
 * *** Update File: src/A.java
 * @@ class A
 *  上下文行
 * -旧行
 * +新行
 * *** Add File: src/B.java
 * +新文件内容
 * *** Delete File: src/Old.java
 * *** End Patch
 * </pre>
 *
 * <p>与 {@link EditFileTool} 同样的硬约束：修改和删除前必须读过该文件；每个 hunk 必须在文件里唯一命中，
 * 不自动选择第一处；整份补丁先在内存中全部校验通过，再统一落盘，校验失败不产生任何改动。
 */
@ToolMeta(name = ToolNames.APPLY_PATCH)
public final class ApplyPatchTool extends BoundTool<ApplyPatchTool.Args> implements WritesFiles {
    public record Args(@Param(
        desc = "完整补丁文本，支持 Codex V4A（*** Begin Patch...*** End Patch）及标准 Unified/Git Diff（--- a/... +++ b/...）") String patch) {
    }

    private static final int ANCHOR_WINDOW_RADIUS = 8;
    private static final int ANCHOR_LINE_MAX_CHARS = 160;
    private static final int NON_BLANK_DRIFT_MIN_LINES = 3;
    private static final int MAX_AMBIGUOUS_PREVIEW_HITS = 4;
    private static final int AMBIGUOUS_CONTEXT_LINES = 2;
    private static final int PREFERRED_LINE_CLOSE_DISTANCE = 8;
    private static final int PREFERRED_LINE_MAX_DISTANCE = 50;
    private static final int PREFERRED_LINE_MIN_MARGIN = 15;
    private static final int PREFERRED_LINE_RATIO_FACTOR = 2;

    private final PathValidator paths;
    private final SnapshotSink snapshots;
    private final ReadGuard reads;
    private final PostEditDiagnostics diagnostics;
    private final EditOscillationTracker oscillationTracker;

    public ApplyPatchTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads) {
        this(paths, snapshots, reads, PostEditDiagnostics.none());
    }

    public ApplyPatchTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads,
        PostEditDiagnostics diagnostics) {
        this(paths, snapshots, reads, diagnostics, EditOscillationTracker.forGuard(reads));
    }

    public ApplyPatchTool(PathValidator paths, SnapshotSink snapshots, ReadGuard reads, PostEditDiagnostics diagnostics,
        EditOscillationTracker oscillationTracker) {
        super(Args.class);
        this.paths = Objects.requireNonNull(paths, "paths must not be null");
        this.snapshots = Objects.requireNonNull(snapshots, "snapshots must not be null");
        this.reads = reads == null ? ReadGuard.allowAll() : reads;
        this.diagnostics = diagnostics == null ? PostEditDiagnostics.none() : diagnostics;
        this.oscillationTracker =
            oscillationTracker == null ? EditOscillationTracker.forGuard(reads) : oscillationTracker;
    }

    @Override
    public String execute(Args args) {
        return executeResult(args).text();
    }

    @Override
    protected ToolResult executeResult(Args args) {
        String patch = args == null ? null : args.patch();
        if (patch == null || patch.isBlank()) {
            return ToolResult.text("ERROR: 缺少参数 patch");
        }
        List<Operation> operations;
        try {
            operations = new PatchParser(UnifiedDiffAdapter.normalize(patch)).parse();
        } catch (IllegalArgumentException e) {
            return ToolResult.text("ERROR: 补丁格式错误：" + e.getMessage());
        }
        List<Planned> plan;
        try {
            plan = plan(operations);
        } catch (PatchException e) {
            String errorText = formatPlanError(e.getMessage());
            if (e.failedFile != null) {
                int failures = oscillationTracker.recordPatchFailure(e.failedFile);
                if (failures >= EditOscillationTracker.PATCH_FAILURE_WARN_THRESHOLD) {
                    errorText = errorText + "\n"
                        + EditOscillationTracker.formatPatchFailureWarning(e.displayPath, failures, e.hintLine);
                }
            }
            return ToolResult.text(errorText);
        } catch (IllegalArgumentException e) {
            return ToolResult.text(formatPlanError(e.getMessage()));
        } catch (RuntimeException e) {
            return ToolResult.text("ERROR: " + e.getMessage());
        } catch (IOException e) {
            return ToolResult.text(formatPlanError("读取失败: " + e.getMessage()));
        }

        List<Path> writtenTargets = new ArrayList<>();
        List<FastSyntaxDiagnostics.FileDelta> syntaxDeltas = new ArrayList<>();
        for (Planned step : plan) {
            if (step.kind() == Kind.ADD) {
                writtenTargets.add(step.file());
            } else if (step.kind() == Kind.UPDATE) {
                writtenTargets.add(step.target() != null ? step.target() : step.file());
            }
            if (step.payload().syntaxDelta() != null) {
                syntaxDeltas.add(step.payload().syntaxDelta());
            }
        }
        Object diagBaseline = PostEditDiagnostics.captureBaselineSafe(diagnostics, writtenTargets);

        List<String> applied = new ArrayList<>();
        List<Planned> committed = new ArrayList<>();
        Set<String> changed = new LinkedHashSet<>();
        try {
            for (Planned step : plan) {
                write(step);
                committed.add(step);
                applied.add(step.summary());
                changed.addAll(step.changed());
            }
        } catch (IOException | RuntimeException e) {
            List<String> rollbackErrors = rollback(committed);
            if (rollbackErrors.isEmpty()) {
                return new ToolResult("ERROR: 写入失败: " + e.getMessage() + "。已自动回滚本次补丁的全部已写步骤。", List.of(), List.of());
            }
            String done = applied.isEmpty() ? "没有文件被修改" : "已写入：" + String.join("；", applied);
            return new ToolResult("ERROR: 写入失败: " + e.getMessage() + "。" + done + "；部分回滚失败（"
                + String.join("；", rollbackErrors) + "）。请 read_file 核对当前状态后再继续。", List.copyOf(changed), List.of());
        }
        String text = finalizeCommitted(committed, applied, writtenTargets, syntaxDeltas, diagBaseline);
        return new ToolResult(text, List.copyOf(changed), List.of());
    }

    private String finalizeCommitted(List<Planned> committed, List<String> applied, List<Path> writtenTargets,
        List<FastSyntaxDiagnostics.FileDelta> syntaxDeltas, Object diagBaseline) {
        List<ExactEditBatch.PreviewTarget> previewTargets = new ArrayList<>(committed.size());
        List<String> oscillatingPaths = new ArrayList<>();
        for (Planned step : committed) {
            if (step.kind() == Kind.DELETE || step.kind() == Kind.ADD) {
                oscillationTracker.clear(step.file());
                continue;
            }
            if (step.kind() != Kind.UPDATE) {
                continue;
            }
            FastSyntaxDiagnostics.FileDelta delta = step.payload().syntaxDelta();
            if (delta == null) {
                continue;
            }
            if (step.target() != null) {
                oscillationTracker.clear(step.file());
            }
            Path effectiveTarget = step.target() != null ? step.target() : step.file();
            if (oscillationTracker.recordEdit(effectiveTarget, delta.beforeText(), delta.afterText())) {
                oscillatingPaths.add(delta.displayPath());
            }
            previewTargets.add(new ExactEditBatch.PreviewTarget(delta.displayPath(), delta.afterText(),
                step.payload().postEditRanges()));
        }
        String preview = ExactEditBatch.formatMultiFilePostEditPreview(previewTargets);
        String baseText = "已应用补丁（" + committed.size() + " 个文件）：\n" + String.join("\n", applied)
            + (preview.isEmpty() ? "" : "\n" + preview);
        String text =
            FastSyntaxDiagnostics.appendWithPostEdit(baseText, diagnostics, writtenTargets, syntaxDeltas, diagBaseline);
        if (oscillatingPaths.isEmpty()) {
            return text;
        }
        StringBuilder out = new StringBuilder(text);
        for (String path : oscillatingPaths) {
            out.append('\n').append(EditOscillationTracker.formatWarning(path));
        }
        return out.toString();
    }

    @Override
    public String changedPath(ToolCall call) {
        return null;
    }

    @Override
    public Map<String, Object> approvalBinding(Map<String, Object> args) {
        return ApprovalDiffPreview.forPatch(args);
    }

    // ---- 校验与生成新内容（内存中，不落盘） ----

    private static final class PatchException extends RuntimeException {
        private final Path failedFile;
        private final String displayPath;
        private final Integer hintLine;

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

    private record PatchPayload(byte[] originalBytes, byte[] encodedBytes, List<LineChange> changes,
        List<LineRange> postEditRanges, FastSyntaxDiagnostics.FileDelta syntaxDelta) {
    }

    private record Planned(Kind kind, Path file, Path target, String summary, List<String> changed,
        PatchPayload payload) {
    }

    private List<Planned> plan(List<Operation> rawOperations) throws IOException {
        List<Operation> operations = mergeDuplicateUpdates(rawOperations);
        Set<Path> seen = new HashSet<>();
        List<Planned> plan = new ArrayList<>();
        for (Operation op : operations) {
            Path file = paths.resolveWritable(op.path());
            String shown = paths.display(file);
            Checks.isTrue(seen.add(file), () -> new PatchException("同一文件在补丁中出现多次：" + shown));
            switch (op.kind()) {
                case ADD -> {
                    Checks.isTrue(!Files.exists(file),
                        () -> new PatchException("文件已存在: " + shown + "，修改请用 Update File"));
                    String placeholder = OmissionPlaceholderGuard.findPlaceholderLine(op.addLines(), List.of());
                    Checks.isTrue(placeholder == null,
                        () -> new PatchException(OmissionPlaceholderGuard.formatError(shown, placeholder)));
                    String content = String.join("\n", op.addLines()) + (op.addLines().isEmpty() ? "" : "\n");
                    FastSyntaxDiagnostics.FileDelta delta =
                        new FastSyntaxDiagnostics.FileDelta(file, shown, null, content);
                    PatchPayload payload =
                        new PatchPayload(null, content.getBytes(StandardCharsets.UTF_8), List.of(), List.of(), delta);
                    plan.add(new Planned(Kind.ADD, file, null, "新增 " + shown + "（" + op.addLines().size() + " 行）",
                        List.of(shown), payload));
                }
                case DELETE -> {
                    requireExistingFile(file, shown);
                    requireObservedForDelete(file, shown);
                    PatchPayload payload = new PatchPayload(Files.readAllBytes(file), null, List.of(), List.of(), null);
                    plan.add(new Planned(Kind.DELETE, file, null, "删除 " + shown, List.of(shown), payload));
                }
                case UPDATE -> {
                    Planned update = planUpdate(op, file, shown);
                    if (update.target() != null) {
                        boolean fresh = seen.add(update.target());
                        Checks.isTrue(fresh,
                            () -> new PatchException("同一文件在补丁中出现多次：" + paths.display(update.target())));
                    }
                    plan.add(update);
                }
                default -> throw new IllegalStateException("不支持的补丁操作类型：" + op.kind());
            }
        }
        return plan;
    }

    /** 合并同一补丁中针对同一文件的多个 Update File 段落，避免因模型分段写补丁而整批拒绝。 */
    private List<Operation> mergeDuplicateUpdates(List<Operation> rawOperations) {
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

    private String mergeMoveTo(String first, String second, String shown) {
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
        Checks.isTrue(firstPath.equals(secondPath), () -> new PatchException("同一文件在补丁中出现多次且指定了冲突的重命名目标：" + shown));
        return first;
    }

    private Planned planUpdate(Operation op, Path file, String shown) throws IOException {
        requireExistingFile(file, shown);
        try {
            return planUpdateExisting(op, file, shown);
        } catch (PatchException e) {
            throw e.withFile(file, shown);
        }
    }

    private Planned planUpdateExisting(Operation op, Path file, String shown) throws IOException {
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
        byte[] originalBytes = EditableText.readBytesForPatch(file, shown);
        EditableText.DecodedText decoded = EditableText.decode(originalBytes);
        PatchedText updated;
        try {
            updated = applyHunks(decoded.text(), op.hunks(), shown);
        } catch (PatchException e) {
            reads.invalidateDeliveredView(file);
            throw e;
        }

        // 与 EditFileTool 对齐：每个 hunk 已通过唯一匹配验证且已校验新鲜度，
        // 不再因先前仅读过文件局部行段而拒绝唯一命中的补丁修改。
        Path target = file;
        String targetShown = shown;
        if (op.moveTo() != null && !op.moveTo().isBlank()) {
            Path resolvedTarget = paths.resolveWritable(op.moveTo());
            String resolvedShown = paths.display(resolvedTarget);
            Checks.isTrue(resolvedTarget.equals(file) || !Files.exists(resolvedTarget),
                () -> new PatchException("重命名目标已存在: " + resolvedShown));
            target = resolvedTarget;
            targetShown = resolvedShown;
        }
        boolean moved = !target.equals(file);
        Checks.isTrue(moved || !updated.text().equals(decoded.text()), () -> new PatchException(
            shown + " 的补丁未产生任何实际改动（所有 hunk 修改前后内容完全相同）。" + "请先确认目标修改是否已生效（可用 git_diff 核对），或检查 +/- 行是否漏写变更内容"));
        List<String> changed = moved ? List.of(shown, targetShown) : List.of(shown);
        String rangeNote = updated.lineRanges().isEmpty() ? "" : "，" + String.join(", ", updated.lineRanges());
        String summary = (moved ? "重命名 " + shown + " → " + targetShown : "修改 " + shown) + "（+" + updated.added() + " -"
            + updated.removed() + rangeNote + "）";
        FastSyntaxDiagnostics.FileDelta delta =
            new FastSyntaxDiagnostics.FileDelta(target, targetShown, decoded.text(), updated.text());
        PatchPayload payload = new PatchPayload(originalBytes, decoded.encode(updated.text()), updated.changes(),
            updated.postEditRanges(), delta);
        return new Planned(Kind.UPDATE, file, moved ? target : null, summary, changed, payload);
    }

    private static final java.util.regex.Pattern UNIFIED_HEADER =
        java.util.regex.Pattern.compile("^-(\\d+)(?:,\\d+)?(?:\\s+\\+\\d+(?:,\\d+)?)?(?:\\s*@@\\s*(.*))?$");

    private static String formatPlanError(String detail) {
        String message = detail == null ? "" : detail.strip();
        String sep = message.endsWith("。") || message.endsWith(".") ? "" : "。";
        return "ERROR: " + message + sep + "补丁未应用，文件均未修改。";
    }

    private record PatchedText(String text, int added, int removed, List<LineRange> postEditRanges,
        List<LineChange> changes) {
        List<String> lineRanges() {
            return postEditRanges.stream()
                .map(r -> r.start() == r.end() ? "L" + r.start() : "L" + r.start() + "-L" + r.end()).toList();
        }
    }

    private record LocatedHunk(int position, int matchedOldCount, String searchBaseIndent, String fileBaseIndent,
        boolean nonBlankDrift) {
        static LocatedHunk exact(int position, int oldCount) {
            return new LocatedHunk(position, oldCount, null, null, false);
        }

        boolean needsReindent() {
            return searchBaseIndent != null && fileBaseIndent != null && !searchBaseIndent.equals(fileBaseIndent);
        }
    }

    private record ResolvedHunk(int index, Hunk hunk, LocatedHunk located, int origStart, int origEnd) {
    }

    private record HeaderScope(int start, int preferredLine, int scopeEndExclusive) {
        static HeaderScope plain(int start) {
            return new HeaderScope(start, -1, Integer.MAX_VALUE);
        }
    }

    private record TextFormat(String bom, String eol, boolean trailingNewline) {
    }

    private static PatchedText applyHunks(String original, List<Hunk> hunks, String shown) {
        String bom = original.startsWith("\uFEFF") ? "\uFEFF" : "";
        String body = bom.isEmpty() ? original : original.substring(1);
        String eol = ExactEditBatch.dominantEol(body);
        String normalized = body.replace("\r\n", "\n").replace('\r', '\n');
        boolean trailingNewline = normalized.endsWith("\n");
        TextFormat format = new TextFormat(bom, eol, trailingNewline);
        List<String> originalLines =
            new ArrayList<>(normalized.isEmpty() ? List.of() : List.of(normalized.split("\n", -1)));
        if (trailingNewline) {
            originalLines.remove(originalLines.size() - 1);
        }
        List<String> lines = new ArrayList<>(originalLines);

        int cursor = 0;
        int added = 0;
        int removed = 0;
        List<LineRange> postEditRanges = new ArrayList<>(hunks.size());
        List<LineChange> changes = new ArrayList<>(hunks.size());
        for (int i = 0; i < hunks.size(); i++) {
            Hunk hunk = hunks.get(i);
            boolean headerAnchored = hunk.header() != null && !hunk.header().isBlank();
            int originalCursor = cursor - added + removed;
            if (cursor > 0 && shouldFallbackOutOfOrder(lines, originalLines, hunk, cursor, originalCursor)) {
                return applyHunksOutOfOrder(originalLines, hunks, shown, format);
            }
            HeaderScope scope = resolveHunkScope(lines, hunk, cursor, shown, i + 1);
            LocatedHunk located =
                locateHunkOrFallback(lines, originalLines, hunk, scope, cursor > 0 && hunks.size() > 1, shown, i + 1);
            if (located == null) {
                return applyHunksOutOfOrder(originalLines, hunks, shown, format);
            }
            int position = located.position();
            int oldCount = located.matchedOldCount();
            // 上一处替换可能已推移后续行；仅对真正删改的区间做未读核对，不把未改动上下文行算进涉改范围。
            int originalPosition = position - added + removed;
            int[] changedSpan = changedOldSpan(hunk, originalPosition, oldCount);
            List<String> replacement = buildReplacement(lines, position, hunk, located);
            changes.add(new LineChange(changedSpan[0], changedSpan[1], replacement.size() - oldCount));
            replaceLines(lines, position, oldCount, replacement);
            postEditRanges.add(toPostEditRange(position, replacement.size()));
            cursor = position + replacement.size();
            removed += oldCount;
            added += replacement.size();
        }
        return finishPatchedText(lines, format, added, removed, postEditRanges, changes);
    }

    private static HeaderScope resolveHunkScope(List<String> lines, Hunk hunk, int cursor, String shown, int number) {
        if (hunk.header() == null || hunk.header().isBlank()) {
            return HeaderScope.plain(cursor);
        }
        HeaderScope scope = resolveHeaderScope(lines, hunk.header(), cursor);
        if (scope != null) {
            return scope;
        }
        Checks.isTrue(!hunk.oldLines().isEmpty(),
            () -> new PatchException(shown + " 的 hunk " + number + " 找不到定位行 @@ " + hunk.header()));
        return HeaderScope.plain(cursor);
    }

    /** 多 hunk 场景下若带 @@ 头的后续 hunk 指向游标之前的符号或原文件行号，提前切换原文件独立乱序解析。 */
    private static boolean shouldFallbackOutOfOrder(List<String> lines, List<String> originalLines, Hunk hunk,
        int cursor, int originalCursor) {
        if (hunk.header() == null || hunk.header().isBlank()) {
            return false;
        }
        int preferredLine = parseUnifiedPreferredLine(hunk.header());
        if (preferredLine > 0 && preferredLine <= originalCursor) {
            return true;
        }
        return resolveHeaderScope(lines, hunk.header(), cursor) == null
            && resolveHeaderScope(originalLines, hunk.header(), 0) != null;
    }

    private static int parseUnifiedPreferredLine(String header) {
        var unified = UNIFIED_HEADER.matcher(header.strip());
        return unified.matches() ? Integer.parseInt(unified.group(1)) : -1;
    }

    private static int insertionPosition(List<String> lines, HeaderScope scope, boolean headerAnchored) {
        if (!headerAnchored) {
            return lines.size();
        }
        if (scope.preferredLine() > 0 && scope.scopeEndExclusive() == Integer.MAX_VALUE) {
            return Math.max(scope.start(), Math.min(lines.size(), scope.preferredLine()));
        }
        return scope.start();
    }

    private static boolean isHeaderAnchored(Hunk hunk) {
        return hunk.header() != null && !hunk.header().isBlank();
    }

    /** 单调推进优先；多 hunk 场景下无论是否带 @@ 锚点，定位失败且原文件存在更早匹配时均回退按原文件行号独立重排。 */
    private static LocatedHunk locateHunkOrFallback(List<String> lines, List<String> originalLines, Hunk hunk,
        HeaderScope scope, boolean allowOutOfOrder, String shown, int number) {
        boolean headerAnchored = isHeaderAnchored(hunk);
        if (hunk.oldLines().isEmpty()) {
            return LocatedHunk.exact(insertionPosition(lines, scope, headerAnchored), 0);
        }
        try {
            return locate(lines, hunk, scope, shown, number);
        } catch (PatchException failure) {
            if (allowOutOfOrder && (findEarlierMatch(originalLines, hunk.oldLines(), originalLines.size()) >= 0
                || (headerAnchored && resolveHeaderScope(originalLines, hunk.header(), 0) != null))) {
                return null;
            }
            throw failure;
        }
    }

    /**
     * 乱序回退：每个 hunk 都在原始行表上独立唯一解析（带显式 @@ 锚点的仍严格从自身锚点查找并受行号消歧约束），
     * 校验互不重叠后按原文件行号升序应用，确保行号偏移与未读守卫 100% 精确。
     */
    private static PatchedText applyHunksOutOfOrder(List<String> originalLines, List<Hunk> hunks, String shown,
        TextFormat format) {
        List<ResolvedHunk> resolved = new ArrayList<>(hunks.size());
        for (int i = 0; i < hunks.size(); i++) {
            Hunk hunk = hunks.get(i);
            boolean headerAnchored = hunk.header() != null && !hunk.header().isBlank();
            HeaderScope scope = resolveHunkScope(originalLines, hunk, 0, shown, i + 1);
            LocatedHunk located = hunk.oldLines().isEmpty()
                ? LocatedHunk.exact(insertionPosition(originalLines, scope, headerAnchored), 0)
                : locate(originalLines, hunk, scope, shown, i + 1);
            int origStart = located.position();
            int origEnd = origStart + located.matchedOldCount();
            resolved.add(new ResolvedHunk(i, hunk, located, origStart, origEnd));
        }
        resolved.sort((a, b) -> a.origStart() != b.origStart() ? Integer.compare(a.origStart(), b.origStart())
            : Integer.compare(a.index(), b.index()));
        for (int i = 1; i < resolved.size(); i++) {
            ResolvedHunk prev = resolved.get(i - 1);
            ResolvedHunk curr = resolved.get(i);
            Checks.isTrue(prev.origEnd() <= curr.origStart(), () -> new PatchException(shown + " 的 hunk "
                + (prev.index() + 1) + " 与 hunk " + (curr.index() + 1) + " 存在重叠修改区间，请合并为一个 hunk 后重试"));
        }
        List<String> lines = new ArrayList<>(originalLines);
        int added = 0;
        int removed = 0;
        List<LineRange> postEditRanges = new ArrayList<>(resolved.size());
        List<LineChange> changes = new ArrayList<>(resolved.size());
        for (ResolvedHunk item : resolved) {
            Hunk hunk = item.hunk();
            int oldCount = item.located().matchedOldCount();
            int position = item.origStart() + added - removed;
            int[] changedSpan = changedOldSpan(hunk, item.origStart(), oldCount);
            List<String> replacement = buildReplacement(lines, position, hunk, item.located());
            changes.add(new LineChange(changedSpan[0], changedSpan[1], replacement.size() - oldCount));
            replaceLines(lines, position, oldCount, replacement);
            postEditRanges.add(toPostEditRange(position, replacement.size()));
            removed += oldCount;
            added += replacement.size();
        }
        return finishPatchedText(lines, format, added, removed, postEditRanges, changes);
    }

    private static List<String> buildReplacement(List<String> lines, int position, Hunk hunk, LocatedHunk located) {
        if (located.nonBlankDrift()) {
            return buildNonBlankDriftReplacement(lines, position, hunk, located);
        }
        List<String> replacement = new ArrayList<>();
        int oldIndex = 0;
        for (Line line : hunk.ordered()) {
            switch (line.mark()) {
                case ' ' -> replacement.add(lines.get(position + oldIndex++));
                case '-' -> oldIndex++;
                default -> replacement.add(located.needsReindent()
                    ? ExactEditBatch.reindentLine(line.text(), located.searchBaseIndent(), located.fileBaseIndent())
                    : line.text());
            }
        }
        return replacement;
    }

    /** 档位 5 空行漂移匹配落盘：按非空行序列与文件实际区间对齐，保留上下文间原有空行，仅删改真正命中的行。 */
    private static List<String> buildNonBlankDriftReplacement(List<String> lines, int position, Hunk hunk,
        LocatedHunk located) {
        List<String> replacement = new ArrayList<>();
        int spanLimit = located.matchedOldCount();
        int fileIdx = 0;
        char prevMark = ' ';
        for (Line line : hunk.ordered()) {
            char mark = line.mark();
            if (mark == '+') {
                replacement.add(located.needsReindent()
                    ? ExactEditBatch.reindentLine(line.text(), located.searchBaseIndent(), located.fileBaseIndent())
                    : line.text());
                prevMark = mark;
                continue;
            }
            if (line.text().isBlank()) {
                if (fileIdx < spanLimit && lines.get(position + fileIdx).isBlank()) {
                    if (mark == ' ') {
                        replacement.add(lines.get(position + fileIdx));
                    }
                    fileIdx++;
                }
                prevMark = mark;
                continue;
            }
            while (fileIdx < spanLimit && lines.get(position + fileIdx).isBlank()) {
                if (mark == ' ' || prevMark != '-') {
                    replacement.add(lines.get(position + fileIdx));
                }
                fileIdx++;
            }
            if (fileIdx < spanLimit) {
                if (mark == ' ') {
                    replacement.add(lines.get(position + fileIdx));
                }
                fileIdx++;
            }
            prevMark = mark;
        }
        return replacement;
    }

    private static void replaceLines(List<String> lines, int position, int oldCount, List<String> replacement) {
        for (int r = 0; r < oldCount; r++) {
            lines.remove(position);
        }
        lines.addAll(position, replacement);
    }

    private static LineRange toPostEditRange(int position, int replacementSize) {
        int startLine = position + 1;
        int endLine = replacementSize == 0 ? startLine : position + replacementSize;
        return new LineRange(startLine, endLine);
    }

    private static PatchedText finishPatchedText(List<String> lines, TextFormat format, int added, int removed,
        List<LineRange> postEditRanges, List<LineChange> changes) {
        String text =
            format.bom() + String.join("\n", lines) + (format.trailingNewline() && !lines.isEmpty() ? "\n" : "");
        return new PatchedText(text.replace("\n", format.eol()), added, removed, List.copyOf(postEditRanges),
            List.copyOf(changes));
    }

    /** 计算 hunk 真正删改的原文件 1-based 行区间，避免把未改动的上下文行误算为未读区。 */
    private static int[] changedOldSpan(Hunk hunk, int originalPosition, int oldCount) {
        List<Line> ordered = hunk.ordered();
        int oldOffset = 0;
        int first = Integer.MAX_VALUE;
        int last = 0;
        for (int i = 0; i < ordered.size(); i++) {
            char mark = ordered.get(i).mark();
            if (mark == ' ') {
                oldOffset++;
            } else if (mark == '-') {
                int lineNo = originalPosition + oldOffset + 1;
                first = Math.min(first, lineNo);
                last = Math.max(last, lineNo);
                oldOffset++;
            } else {
                boolean pairedWithDelete = (i > 0 && ordered.get(i - 1).mark() == '-')
                    || (i + 1 < ordered.size() && ordered.get(i + 1).mark() == '-');
                if (!pairedWithDelete) {
                    int anchor = oldOffset == 0 && oldCount > 0 ? originalPosition + 1
                        : Math.max(1, originalPosition + oldOffset);
                    first = Math.min(first, anchor);
                    last = Math.max(last, anchor);
                }
            }
        }
        if (first <= last) {
            return new int[] {first, last};
        }
        int fallbackStart = oldCount == 0 ? Math.max(1, originalPosition) : originalPosition + 1;
        int fallbackEnd = Math.max(fallbackStart, originalPosition + oldCount);
        return new int[] {fallbackStart, fallbackEnd};
    }

    /**
     * 4 档 Codex V4A 容错唯一命中：精确 → 忽略行尾空白 → 相对缩进偏移 → 忽略首尾空白 / Unicode 标点归一化；
     * 支持基于 @@ 符号作用域与 unified 行号头的唯一上下文消歧；仍命中多处时输出全部行号与 ±3 行区分片段。
     */
    private static LocatedHunk locate(List<String> lines, Hunk hunk, HeaderScope scope, String shown, int number) {
        List<String> wanted = hunk.oldLines();
        int from = scope.start();

        // 档位 1 & 2：精确、忽略行尾空白
        LocatedHunk exactOrTrailing =
            locateByNormalizedModes(new ModeQuery(lines, wanted, hunk.endOfFile(), scope, shown, number, false),
                List.of(UnaryOperator.identity(), String::stripTrailing));
        if (exactOrTrailing != null) {
            return exactOrTrailing;
        }

        // 档位 3：整体缩进偏移（与 ExactEditBatch 共享逻辑，自动重排 + 新增行缩进）
        LocatedHunk relativeIndent = locateByRelativeIndent(lines, wanted, hunk.endOfFile(), scope, shown, number);
        if (relativeIndent != null) {
            return relativeIndent;
        }

        // 档位 4：忽略首尾空白（对 Python/YAML 禁用）+ Unicode 标点与内部连续空白归一化（自动对齐新增行缩进）
        boolean indentSensitive = isIndentSensitive(shown);
        List<UnaryOperator<String>> tier4Modes =
            indentSensitive ? List.of(s -> ExactEditBatch.normalizeUnicodePunctuation(s).stripTrailing())
                : List.of(String::strip, s -> ExactEditBatch.normalizeUnicodePunctuation(s).strip(),
                    ExactEditBatch::collapseInlineWhitespaceAndUnicode);
        LocatedHunk fuzzy = locateByNormalizedModes(
            new ModeQuery(lines, wanted, hunk.endOfFile(), scope, shown, number, !indentSensitive), tier4Modes);
        if (fuzzy != null) {
            return fuzzy;
        }

        // 档位 5：多行非空行序列唯一匹配（容忍空行增删漂移，对 Python/YAML 禁用，至少 3 个非空行才启用）
        LocatedHunk nonBlank = locateByNonBlankLines(lines, wanted, hunk.endOfFile(), scope, shown, number);
        if (nonBlank != null) {
            return nonBlank;
        }

        String orderHint = "";
        int earlier = -1;
        if (from > 0) {
            earlier = findEarlierMatch(lines, wanted, from);
            if (earlier >= 0) {
                orderHint = "\n注意：匹配内容实际出现在第 " + (earlier + 1) + " 行，位于当前 @@ 或上一 hunk 起点之前，请检查 hunk 顺序或 @@ 头。";
            }
        }
        Integer hintLine = scope.preferredLine() > 0 ? Integer.valueOf(scope.preferredLine())
            : earlier >= 0 ? Integer.valueOf(earlier + 1) : null;
        String anchorWindow = formatAnchorWindow(lines, hunk, scope);
        String anchorPart = anchorWindow.isEmpty() ? "" : "\n" + anchorWindow;
        String firstLine = wanted.getFirst();
        String excerpt = ExactEditBatch.closestExcerpt(lines, wanted);
        String headerMsg = shown + " 的 hunk " + number + " 没有找到对应原文";
        if (excerpt.isEmpty()) {
            throw new PatchException(headerMsg + "（文件内未找到高相似度片段，请先 read_file 核对；首行：" + Texts.oneLine(firstLine, 80)
                + "）" + orderHint + anchorPart, hintLine);
        }
        String prefix =
            anchorPart.isEmpty() ? headerMsg + "。最接近的文件片段：\n" : headerMsg + "。" + anchorPart + "\n最接近的文件片段：\n";
        throw new PatchException(
            prefix + excerpt + orderHint + "\n请基于该片段重写 hunk（首行：" + Texts.oneLine(firstLine, 80) + "）", hintLine);
    }

    /** 定位失败时若存在 @@ 行号头或 @@ 符号锚点，直接回显该锚点 ±8 行带行号原文，帮助模型 1 轮修正 hunk。 */
    private static String formatAnchorWindow(List<String> lines, Hunk hunk, HeaderScope scope) {
        if (lines == null || lines.isEmpty() || scope == null) {
            return "";
        }
        int anchorLine;
        String label;
        if (scope.preferredLine() > 0) {
            anchorLine = scope.preferredLine();
            label = "@@ -" + anchorLine;
        } else if (hunk.header() != null && !hunk.header().isBlank() && scope.start() > 0) {
            anchorLine = scope.start();
            label = "@@ " + Texts.oneLine(hunk.header(), 40);
        } else {
            return "";
        }
        int total = lines.size();
        int clamped = Math.max(1, Math.min(total, anchorLine));
        int windowFrom = Math.max(1, clamped - ANCHOR_WINDOW_RADIUS);
        int windowTo = Math.min(total, clamped + ANCHOR_WINDOW_RADIUS);
        StringBuilder out = new StringBuilder();
        out.append("定位点（").append(label).append("）附近第 ").append(windowFrom).append('-').append(windowTo).append(" 行");
        if (anchorLine > total) {
            out.append("（超出文件总行数 ").append(total).append("，以下为末尾实际内容）：");
        } else {
            out.append("实际内容：");
        }
        for (int line = windowFrom; line <= windowTo; line++) {
            out.append(line == clamped && anchorLine <= total ? "\n> " : "\n  ").append(line).append(": ")
                .append(Texts.oneLine(lines.get(line - 1), ANCHOR_LINE_MAX_CHARS));
        }
        return out.toString();
    }

    /** 档位 5：忽略空行差异的非空行序列唯一匹配，与 ExactEditBatch 档位 6 语义对齐。 */
    private static LocatedHunk locateByNonBlankLines(List<String> lines, List<String> wanted, boolean endOfFile,
        HeaderScope scope, String shown, int number) {
        if (ExactEditBatch.isIndentSensitivePath(shown)) {
            return null;
        }
        List<String> wantedNonBlank =
            wanted.stream().map(ExactEditBatch::collapseInlineWhitespaceAndUnicode).filter(s -> !s.isEmpty()).toList();
        if (wantedNonBlank.size() < NON_BLANK_DRIFT_MIN_LINES) {
            return null;
        }
        List<Integer> fileNonBlankIdx = new ArrayList<>();
        List<String> fileNonBlankText = new ArrayList<>();
        for (int i = scope.start(); i < lines.size(); i++) {
            String trimmed = ExactEditBatch.collapseInlineWhitespaceAndUnicode(lines.get(i));
            if (!trimmed.isEmpty()) {
                fileNonBlankIdx.add(i);
                fileNonBlankText.add(trimmed);
            }
        }
        int need = wantedNonBlank.size();
        if (need > fileNonBlankText.size()) {
            return null;
        }
        List<Integer> hits = new ArrayList<>();
        Map<Integer, Integer> spanCounts = new HashMap<>();
        int startIdx = endOfFile ? fileNonBlankText.size() - need : 0;
        for (int i = startIdx; i <= fileNonBlankText.size() - need; i++) {
            if (!ExactEditBatch.matchesNonBlankSeq(fileNonBlankText, i, wantedNonBlank)) {
                continue;
            }
            int firstSpan = fileNonBlankIdx.get(i);
            int lastSpan = fileNonBlankIdx.get(i + need - 1);
            hits.add(firstSpan);
            spanCounts.put(firstSpan, lastSpan - firstSpan + 1);
        }
        List<Integer> resolved = disambiguateHunkHits(hits, scope);
        if (resolved.size() > 1) {
            throw ambiguousHunk(lines, resolved, wanted.size(), shown, number);
        }
        if (resolved.size() != 1) {
            return null;
        }
        int pos = resolved.getFirst();
        int spanCount = spanCounts.get(pos);
        return new LocatedHunk(pos, spanCount, firstNonBlankIndent(wanted),
            firstNonBlankIndent(lines.subList(pos, pos + spanCount)), true);
    }

    private record ModeQuery(List<String> lines, List<String> wanted, boolean endOfFile, HeaderScope scope,
        String shown, int number, boolean reindent) {
    }

    private static LocatedHunk locateByNormalizedModes(ModeQuery query, List<UnaryOperator<String>> modes) {
        for (UnaryOperator<String> mode : modes) {
            LocatedHunk found = locateSingleNormalizedMode(query, mode);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private static LocatedHunk locateSingleNormalizedMode(ModeQuery q, UnaryOperator<String> mode) {
        int wantedSize = q.wanted().size();
        int from = q.scope().start();
        String[] normWanted = new String[wantedSize];
        for (int i = 0; i < wantedSize; i++) {
            normWanted[i] = mode.apply(q.wanted().get(i));
        }
        if (q.endOfFile()) {
            int at = q.lines().size() - wantedSize;
            if (at >= from && matchesNormalized(q.lines(), normWanted, at, mode)) {
                return buildNormalizedHit(q.lines(), q.wanted(), at, q.reindent());
            }
            return null;
        }
        String[] normLines = new String[q.lines().size()];
        for (int i = from; i < q.lines().size(); i++) {
            normLines[i] = mode.apply(q.lines().get(i));
        }
        List<Integer> hits = new ArrayList<>();
        for (int at = from; at + wantedSize <= q.lines().size(); at++) {
            if (matchesPreNormalized(normLines, normWanted, at)) {
                hits.add(at);
            }
        }
        List<Integer> resolved = disambiguateHunkHits(hits, q.scope());
        if (resolved.size() > 1) {
            throw ambiguousHunk(q.lines(), resolved, wantedSize, q.shown(), q.number());
        }
        return resolved.size() == 1 ? buildNormalizedHit(q.lines(), q.wanted(), resolved.getFirst(), q.reindent())
            : null;
    }

    private static LocatedHunk buildNormalizedHit(List<String> lines, List<String> wanted, int at, boolean reindent) {
        if (!reindent) {
            return LocatedHunk.exact(at, wanted.size());
        }
        return new LocatedHunk(at, wanted.size(), firstNonBlankIndent(wanted),
            firstNonBlankIndent(lines.subList(at, at + wanted.size())), false);
    }

    private static String firstNonBlankIndent(List<String> lines) {
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                int i = 0;
                while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
                    i++;
                }
                return line.substring(0, i);
            }
        }
        return "";
    }

    private static LocatedHunk locateByRelativeIndent(List<String> lines, List<String> wanted, boolean endOfFile,
        HeaderScope scope, String shown, int number) {
        int from = scope.start();
        int wantedSize = wanted.size();
        if (wantedSize > lines.size() - from) {
            return null;
        }
        String[] wantedArray = wanted.toArray(String[]::new);
        String searchBaseIndent = ExactEditBatch.commonMinIndent(wantedArray);
        if (searchBaseIndent == null) {
            return null;
        }
        String[] dedentedNeedle = ExactEditBatch.dedentLines(wantedArray, searchBaseIndent);
        if (dedentedNeedle == null) {
            return null;
        }
        if (endOfFile) {
            int at = lines.size() - wantedSize;
            String fileIndent = at >= from ? matchRelativeIndentAt(lines, at, dedentedNeedle) : null;
            return fileIndent == null ? null : new LocatedHunk(at, wantedSize, searchBaseIndent, fileIndent, false);
        }
        String firstNeedleStripped = dedentedNeedle[0].strip();
        List<Integer> hits = new ArrayList<>();
        Map<Integer, String> indents = new HashMap<>();
        for (int at = from; at + wantedSize <= lines.size(); at++) {
            if (!lines.get(at).strip().equals(firstNeedleStripped)) {
                continue;
            }
            String fileIndent = matchRelativeIndentAt(lines, at, dedentedNeedle);
            if (fileIndent != null) {
                hits.add(at);
                indents.put(at, fileIndent);
            }
        }
        List<Integer> resolved = disambiguateHunkHits(hits, scope);
        if (resolved.size() > 1) {
            throw ambiguousHunk(lines, resolved, wantedSize, shown, number);
        }
        if (resolved.size() == 1) {
            int pos = resolved.getFirst();
            return new LocatedHunk(pos, wantedSize, searchBaseIndent, indents.get(pos), false);
        }
        return null;
    }

    /** 基于 @@ 符号作用域与 unified 行号头消歧；无 @@ 或作用域内仍不唯一时保持严格报错，绝不猜测。 */
    private static List<Integer> disambiguateHunkHits(List<Integer> hits, HeaderScope scope) {
        if (hits.size() <= 1 || scope == null) {
            return hits;
        }
        List<Integer> current = hits;
        if (scope.scopeEndExclusive() < Integer.MAX_VALUE) {
            List<Integer> inScope = current.stream().filter(at -> at < scope.scopeEndExclusive()).toList();
            if (inScope.size() == 1) {
                return inScope;
            }
            if (inScope.size() > 1) {
                current = inScope;
            }
        }
        if (scope.preferredLine() > 0) {
            List<Integer> byLine = disambiguateByPreferredLine(current, scope.preferredLine());
            if (byLine.size() == 1) {
                return byLine;
            }
        }
        return current;
    }

    private static List<Integer> disambiguateByPreferredLine(List<Integer> candidates, int targetLine) {
        int bestAt = -1;
        int bestDist = Integer.MAX_VALUE;
        int secondDist = Integer.MAX_VALUE;
        for (int at : candidates) {
            int dist = Math.abs((at + 1) - targetLine);
            if (dist < bestDist) {
                secondDist = bestDist;
                bestDist = dist;
                bestAt = at;
            } else if (dist < secondDist) {
                secondDist = dist;
            }
        }
        if (bestAt < 0) {
            return candidates;
        }
        if (bestDist == 0 && secondDist > 0) {
            return List.of(bestAt);
        }
        if (bestDist <= PREFERRED_LINE_CLOSE_DISTANCE && secondDist > PREFERRED_LINE_CLOSE_DISTANCE) {
            return List.of(bestAt);
        }
        if (bestDist <= PREFERRED_LINE_MAX_DISTANCE && secondDist - bestDist >= PREFERRED_LINE_MIN_MARGIN
            && secondDist >= bestDist * PREFERRED_LINE_RATIO_FACTOR) {
            return List.of(bestAt);
        }
        return candidates;
    }

    private static String matchRelativeIndentAt(List<String> lines, int start, String[] dedentedNeedle) {
        String[] window = new String[dedentedNeedle.length];
        for (int j = 0; j < dedentedNeedle.length; j++) {
            String line = lines.get(start + j);
            if (line.isBlank() != dedentedNeedle[j].isEmpty()) {
                return null;
            }
            window[j] = line;
        }
        return ExactEditBatch.matchRelativeIndentWindow(window, dedentedNeedle);
    }

    private static PatchException ambiguousHunk(List<String> lines, List<Integer> hits, int wantedSize, String shown,
        int number) {
        int firstLine = hits.getFirst() + 1;
        String exampleHeader = hits.size() > 1 ? "@@ -" + firstLine + " @@ 或 @@ -" + (hits.get(1) + 1) + " @@"
            : "@@ -" + firstLine + " @@";
        return new PatchException(shown + " 的 hunk " + number + " 匹配到多处（第 " + ExactEditBatch.formatZeroBasedLines(hits)
            + " 行），无法唯一定位。请改用带行号定位的 hunk 头（如 " + exampleHeader + "）或补足前后 2–3 行唯一上下文（也可用 @@ 函数/类名 缩小范围）：\n"
            + ExactEditBatch.formatAmbiguousMatches(lines, hits, wantedSize, MAX_AMBIGUOUS_PREVIEW_HITS,
                AMBIGUOUS_CONTEXT_LINES),
            firstLine);
    }

    private static int findEarlierMatch(List<String> lines, List<String> wanted, int limitExclusive) {
        int wantedSize = wanted.size();
        int maxStart = Math.min(limitExclusive - 1, lines.size() - wantedSize);
        if (maxStart < 0) {
            return -1;
        }
        String[] strippedWanted = new String[wantedSize];
        for (int i = 0; i < wantedSize; i++) {
            strippedWanted[i] = wanted.get(i).stripTrailing();
        }
        for (int at = 0; at <= maxStart; at++) {
            boolean ok = true;
            for (int j = 0; j < wantedSize; j++) {
                if (!lines.get(at + j).stripTrailing().equals(strippedWanted[j])) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return at;
            }
        }
        return -1;
    }

    private static boolean isIndentSensitive(String shown) {
        String lower = shown == null ? "" : shown.toLowerCase(Locale.ROOT);
        return lower.endsWith(".py") || lower.endsWith(".yaml") || lower.endsWith(".yml");
    }

    private static boolean matchesPreNormalized(String[] normLines, String[] normWanted, int at) {
        for (int i = 0; i < normWanted.length; i++) {
            if (!normLines[at + i].equals(normWanted[i])) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesNormalized(List<String> lines, String[] normWanted, int at,
        UnaryOperator<String> mode) {
        for (int i = 0; i < normWanted.length; i++) {
            if (!mode.apply(lines.get(at + i)).equals(normWanted[i])) {
                return false;
            }
        }
        return true;
    }

    /** 支持标准 unified diff 行号头（@@ -L,N +L,N @@）及符号定位头（含作用域边界用于多处命中消歧）。 */
    private static HeaderScope resolveHeaderScope(List<String> lines, String header, int from) {
        String trimmed = header.strip();
        var unified = UNIFIED_HEADER.matcher(trimmed);
        if (unified.matches()) {
            int lineNum = Integer.parseInt(unified.group(1));
            String trailing = unified.group(2);
            if (trailing != null && !trailing.isBlank()) {
                int found = indexOfLineNearest(lines, trailing, from, lineNum);
                if (found >= 0) {
                    return new HeaderScope(found + 1, lineNum, findSymbolScopeEnd(lines, found));
                }
            }
            // 不再以 lineNum - 15 截断前文扫描，改为保留 cursor 下界并把 lineNum 仅作为消歧权重。
            return new HeaderScope(from, lineNum, Integer.MAX_VALUE);
        }
        int at = indexOfLine(lines, trimmed, from);
        return at >= 0 ? new HeaderScope(at + 1, -1, findSymbolScopeEnd(lines, at)) : null;
    }

    private static int findSymbolScopeEnd(List<String> lines, int anchorIdx) {
        int anchorIndent = leadingIndentWidth(lines.get(anchorIdx));
        for (int i = anchorIdx + 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            String trimmed = line.strip();
            if (isCommentOnlyLine(trimmed)) {
                continue;
            }
            int indent = leadingIndentWidth(line);
            if (indent <= anchorIndent) {
                if (trimmed.startsWith("}")) {
                    return i + 1;
                }
                if (!trimmed.startsWith("else") && !trimmed.startsWith("catch") && !trimmed.startsWith("finally")) {
                    return i;
                }
            }
        }
        return lines.size();
    }

    private static boolean isCommentOnlyLine(String trimmed) {
        return trimmed.startsWith("//") || trimmed.startsWith("/*") || trimmed.startsWith("*")
            || trimmed.startsWith("#");
    }

    private static int leadingIndentWidth(String line) {
        int width = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == ' ') {
                width++;
            } else if (c == '\t') {
                width += 4;
            } else {
                break;
            }
        }
        return width;
    }

    private static int indexOfLine(List<String> lines, String header, int from) {
        return indexOfLineNearest(lines, header, from, -1);
    }

    private static int indexOfLineNearest(List<String> lines, String header, int from, int preferredLine) {
        String needle = header.strip();
        int targetIdx = preferredLine > 0 ? preferredLine - 1 : -1;
        for (int tier = 0; tier < 3; tier++) {
            int best = -1;
            int bestDist = Integer.MAX_VALUE;
            for (int i = from; i < lines.size(); i++) {
                String stripped = lines.get(i).strip();
                boolean matched = switch (tier) {
                    case 0 -> stripped.equals(needle);
                    case 1 -> stripped.startsWith(needle);
                    default -> stripped.contains(needle);
                };
                if (!matched) {
                    continue;
                }
                if (targetIdx < 0) {
                    return i;
                }
                int dist = Math.abs(i - targetIdx);
                if (dist < bestDist) {
                    bestDist = dist;
                    best = i;
                }
            }
            if (best >= 0) {
                return best;
            }
        }
        return -1;
    }

    private void requireExistingFile(Path file, String shown) {
        Checks.isTrue(Files.exists(file),
            () -> new PatchException("文件不存在: " + shown + WorkspacePathSuggester.formatHint(paths, shown, true)));
        Checks.isTrue(Files.isRegularFile(file), () -> new PatchException("不是普通文件: " + shown));
    }

    private void checkObservedForUpdate(Operation op, Path file, String shown) {
        if (reads.isObservedForTargetedEdit(file)) {
            Checks.isTrue(reads.isFresh(file),
                () -> new PatchException("文件 " + shown + " 自上次读取后已被外部修改，请先 read_file 查看最新内容"));
            return;
        }
        boolean hasAnchoredContent =
            op.hunks().stream().anyMatch(h -> !h.oldLines().isEmpty() || (h.header() != null && !h.header().isBlank()));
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

    // ---- 落盘 ----

    private void requireUnchanged(Path file, byte[] expected) throws IOException {
        String shown = paths.display(file);
        boolean samePath = paths.resolveWritable(shown).equals(file);
        boolean same = samePath && (expected == null ? Files.notExists(file, LinkOption.NOFOLLOW_LINKS)
            : Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.size(file) == expected.length
                && Arrays.equals(Files.readAllBytes(file), expected));
        Checks.isTrue(same, () -> new PatchException(shown + " 已被外部修改，请先 read_file 核对最新内容"));
    }

    private void write(Planned step) throws IOException {
        PatchPayload payload = step.payload();
        switch (step.kind()) {
            case ADD -> {
                Files.createDirectories(step.file().getParent());
                snapshots.beforeWrite(step.file());
                requireUnchanged(step.file(), null);
                boolean created = false;
                try (var out =
                    Files.newOutputStream(step.file(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    created = true;
                    out.write(payload.encodedBytes());
                } catch (IOException e) {
                    if (created) {
                        Files.deleteIfExists(step.file());
                    }
                    throw e;
                }
                snapshots.afterWrite(step.file());
                reads.observed(step.file());
                reads.noteWrite();
            }
            case DELETE -> {
                snapshots.beforeWrite(step.file());
                requireUnchanged(step.file(), payload.originalBytes());
                Files.delete(step.file());
                snapshots.afterWrite(step.file());
                reads.noteWrite();
            }
            case UPDATE -> {
                if (step.target() == null) {
                    snapshots.beforeWrite(step.file());
                    requireUnchanged(step.file(), payload.originalBytes());
                    FileTrees.writeAtomic(step.file(), payload.encodedBytes());
                    snapshots.afterWrite(step.file());
                    reads.observedEdit(step.file(), payload.changes());
                    reads.noteWrite();
                } else {
                    Files.createDirectories(step.target().getParent());
                    snapshots.beforeWrite(step.file());
                    snapshots.beforeWrite(step.target());
                    requireUnchanged(step.target(), null);
                    boolean created = false;
                    try (var out =
                        Files.newOutputStream(step.target(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                        created = true;
                        out.write(payload.encodedBytes());
                    } catch (IOException e) {
                        if (created) {
                            Files.deleteIfExists(step.target());
                        }
                        throw e;
                    }
                    try {
                        requireUnchanged(step.file(), payload.originalBytes());
                        Files.delete(step.file());
                    } catch (IOException | RuntimeException e) {
                        requireUnchanged(step.target(), payload.encodedBytes());
                        Files.deleteIfExists(step.target());
                        throw e;
                    }
                    snapshots.afterWrite(step.file());
                    snapshots.afterWrite(step.target());
                    reads.observed(step.target());
                    reads.noteWrite();
                }
            }
            default -> throw new IllegalStateException("不支持的补丁操作类型：" + step.kind());
        }
    }

    private List<String> rollback(List<Planned> committed) {
        List<String> errors = new ArrayList<>();
        for (int i = committed.size() - 1; i >= 0; i--) {
            Planned step = committed.get(i);
            PatchPayload payload = step.payload();
            try {
                if (step.target() != null) {
                    requireUnchanged(step.file(), null);
                    requireUnchanged(step.target(), payload.encodedBytes());
                } else {
                    requireUnchanged(step.file(), payload.encodedBytes());
                }
                switch (step.kind()) {
                    case ADD -> {
                        Files.deleteIfExists(step.file());
                        snapshots.afterWrite(step.file());
                    }
                    case DELETE -> {
                        FileTrees.writeAtomic(step.file(), payload.originalBytes());
                        snapshots.afterWrite(step.file());
                        reads.observed(step.file());
                    }
                    case UPDATE -> {
                        FileTrees.writeAtomic(step.file(), payload.originalBytes());
                        snapshots.afterWrite(step.file());
                        reads.observed(step.file());
                        if (step.target() != null) {
                            Files.deleteIfExists(step.target());
                            snapshots.afterWrite(step.target());
                        }
                    }
                    default -> {
                    }
                }
            } catch (IOException | RuntimeException rollbackError) {
                errors.add(paths.display(step.file()) + ": " + rollbackError.getMessage());
            }
        }
        return errors;
    }

    @Override
    public List<String> writtenPaths(Map<String, Object> args) {
        Object patch = args == null ? null : args.get("patch");
        return patch instanceof String value ? ToolPaths.fromPatch(UnifiedDiffAdapter.normalize(value)) : List.of();
    }

    @Override
    public boolean confirm(Map<String, Object> args) {
        Object patch = args == null ? null : args.get("patch");
        if (!(patch instanceof String raw) || raw.isBlank()) {
            return false;
        }
        String normalized = UnifiedDiffAdapter.normalize(raw);
        if (ToolPaths.fromPatch(normalized).stream().anyMatch(path -> FileWriteTool.isSensitiveTarget(paths, path))) {
            return true;
        }
        // 同时用 PatchParser 复核归一化后的原始路径，防止超长填充（如 ././.../.env > 300 字符）或标准 Unified Diff 绕过门禁
        try {
            List<Operation> ops = new PatchParser(normalized).parse();
            for (Operation op : ops) {
                if (FileWriteTool.isSensitiveTarget(paths, op.path())
                    || (op.moveTo() != null && FileWriteTool.isSensitiveTarget(paths, op.moveTo()))) {
                    return true;
                }
            }
        } catch (RuntimeException ignored) {
            return false;
        }
        return false;
    }

}
