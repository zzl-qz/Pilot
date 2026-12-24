package com.pilot.core.tool.file;

import com.pilot.core.tool.file.ApplyPatchHeaderScope.HeaderScope;
import com.pilot.core.tool.file.ApplyPatchHunkLocator.LocatedHunk;
import com.pilot.core.tool.file.ApplyPatchPlanner.PatchException;
import com.pilot.core.tool.file.PatchParser.Hunk;
import com.pilot.core.tool.file.PatchParser.Line;
import com.pilot.core.tool.runtime.ReadGuard.LineChange;
import com.pilot.core.tool.runtime.ReadGuard.LineRange;
import com.pilot.kit.util.Checks;
import lombok.Getter;

import java.util.ArrayList;
import java.util.List;

/**
 * 补丁 hunk 内存应用引擎：按单调游标优先、乱序多 hunk 自动回退原文件升序重排的策略合成新文本与行变更记录
 */
final class ApplyPatchHunkApplier {

    private ApplyPatchHunkApplier() {
    }

    /** 把一个文件的所有 hunk 应用到原文本，保留原 BOM 与主导换行符，并产出 ReadGuard 偏移与修改后预览行段 */
    static PatchedText applyHunks(String original, List<Hunk> hunks, String shown) {
        // 1. 提取 BOM 与主导换行符，拆分为纯行表供内存编辑
        String bom = original.startsWith("\uFEFF") ? "\uFEFF" : "";
        String body = bom.isEmpty() ? original : original.substring(1);
        String eol = ExactEditTextSupport.dominantEol(body);
        String normalized = ExactEditTextSupport.normalizeEol(body);
        boolean trailingNewline = normalized.endsWith("\n");
        TextFormat format = new TextFormat(bom, eol, trailingNewline);

        List<String> originalLines = new ArrayList<>(
                normalized.isEmpty() ? List.of() : List.of(normalized.split("\n", -1)));
        if (trailingNewline) {
            originalLines.remove(originalLines.size() - 1);
        }
        List<String> lines = new ArrayList<>(originalLines);

        // 2. 单调顺序应用各 hunk；若检测到逆序引用则自动切换为原文件独立乱序解析
        int cursor = 0;
        int added = 0;
        int removed = 0;
        List<LineRange> postEditRanges = new ArrayList<>(hunks.size());
        List<LineChange> changes = new ArrayList<>(hunks.size());
        for (int i = 0; i < hunks.size(); i++) {
            Hunk hunk = hunks.get(i);
            int originalCursor = cursor - added + removed;
            if (cursor > 0 && shouldFallbackOutOfOrder(lines, originalLines, hunk, cursor, originalCursor)) {
                return applyHunksOutOfOrder(originalLines, hunks, shown, format);
            }
            HeaderScope scope = resolveHunkScope(lines, hunk, cursor, shown, i + 1);
            LocatedHunk located = locateHunkOrFallback(lines, originalLines, hunk, scope,
                    cursor > 0 && hunks.size() > 1, shown, i + 1);
            if (located == null) {
                return applyHunksOutOfOrder(originalLines, hunks, shown, format);
            }
            int position = located.getPosition();
            int oldCount = located.getMatchedOldCount();
            // 上一处替换可能已推移后续行；仅对真正删改的区间记录行变更，不把未改动上下文行算进涉改范围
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
        if (!isHeaderAnchored(hunk)) {
            return HeaderScope.plain(cursor);
        }
        HeaderScope scope = ApplyPatchHeaderScope.resolveHeaderScope(lines, hunk.header(), cursor);
        if (scope != null) {
            return scope;
        }
        Checks.isTrue(!hunk.oldLines().isEmpty(),
                () -> new PatchException(shown + " 的 hunk " + number + " 找不到定位行 @@ " + hunk.header()));
        return HeaderScope.plain(cursor);
    }

    /**
     * 多 hunk 场景下若带 @@ 头的后续 hunk 指向游标之前的符号或原文件行号，提前切换原文件独立乱序解析
     */
    private static boolean shouldFallbackOutOfOrder(List<String> lines, List<String> originalLines, Hunk hunk,
            int cursor, int originalCursor) {
        if (!isHeaderAnchored(hunk)) {
            return false;
        }
        int preferredLine = ApplyPatchHeaderScope.parseUnifiedPreferredLine(hunk.header());
        if (preferredLine > 0 && preferredLine <= originalCursor) {
            return true;
        }
        return ApplyPatchHeaderScope.resolveHeaderScope(lines, hunk.header(), cursor) == null
                && ApplyPatchHeaderScope.resolveHeaderScope(originalLines, hunk.header(), 0) != null;
    }

    private static int insertionPosition(List<String> lines, HeaderScope scope, boolean headerAnchored) {
        if (!headerAnchored) {
            return lines.size();
        }
        if (scope.getPreferredLine() > 0 && scope.getScopeEndExclusive() == Integer.MAX_VALUE) {
            return Math.max(scope.getStart(), Math.min(lines.size(), scope.getPreferredLine()));
        }
        return scope.getStart();
    }

    private static boolean isHeaderAnchored(Hunk hunk) {
        return hunk.header() != null && !hunk.header().isBlank();
    }

    /**
     * 单调推进优先；多 hunk 场景下定位失败且原文件存在更早匹配时回退按原文件行号独立重排
     */
    private static LocatedHunk locateHunkOrFallback(List<String> lines, List<String> originalLines, Hunk hunk,
            HeaderScope scope, boolean allowOutOfOrder, String shown, int number) {
        // 纯新增 hunk（无旧行）直接算插入点，否则走 5 档定位器
        boolean headerAnchored = isHeaderAnchored(hunk);
        if (hunk.oldLines().isEmpty()) {
            return LocatedHunk.exact(insertionPosition(lines, scope, headerAnchored), 0);
        }
        try {
            return ApplyPatchHunkLocator.locate(lines, hunk, scope, shown, number);
        } catch (PatchException failure) {
            // 多 hunk 且模型写颠倒顺序时，在原文件更靠前的位置能找到就返回 null 触发乱序重排
            if (allowOutOfOrder
                    && (ApplyPatchHunkLocator.findEarlierMatch(originalLines, hunk.oldLines(), originalLines.size()) >= 0
                            || (headerAnchored
                                    && ApplyPatchHeaderScope.resolveHeaderScope(originalLines, hunk.header(), 0) != null))) {
                return null;
            }
            throw failure;
        }
    }

    /**
     * 乱序回退：每个 hunk 在原始行表上独立唯一解析，校验互不重叠后按原文件行号升序应用
     */
    private static PatchedText applyHunksOutOfOrder(List<String> originalLines, List<Hunk> hunks, String shown,
            TextFormat format) {
        // 1. 每个 hunk 都以未修改的原始行表为基准独立定位，避免相互干扰行号
        List<ResolvedHunk> resolved = new ArrayList<>(hunks.size());
        for (int i = 0; i < hunks.size(); i++) {
            Hunk hunk = hunks.get(i);
            boolean headerAnchored = isHeaderAnchored(hunk);
            HeaderScope scope = resolveHunkScope(originalLines, hunk, 0, shown, i + 1);
            LocatedHunk located = hunk.oldLines().isEmpty()
                    ? LocatedHunk.exact(insertionPosition(originalLines, scope, headerAnchored), 0)
                    : ApplyPatchHunkLocator.locate(originalLines, hunk, scope, shown, i + 1);
            int origStart = located.getPosition();
            int origEnd = origStart + located.getMatchedOldCount();
            resolved.add(new ResolvedHunk(i, hunk, located, origStart, origEnd));
        }

        // 2. 按原文件起始行升序排列，并硬性校验相邻 hunk 区间不能重叠
        resolved.sort((a, b) -> a.getOrigStart() != b.getOrigStart()
                ? Integer.compare(a.getOrigStart(), b.getOrigStart())
                : Integer.compare(a.getIndex(), b.getIndex()));
        for (int i = 1; i < resolved.size(); i++) {
            ResolvedHunk prev = resolved.get(i - 1);
            ResolvedHunk curr = resolved.get(i);
            Checks.isTrue(prev.getOrigEnd() <= curr.getOrigStart(), () -> new PatchException(shown + " 的 hunk "
                    + (prev.getIndex() + 1) + " 与 hunk " + (curr.getIndex() + 1) + " 存在重叠修改区间，请合并为一个 hunk 后重试"));
        }

        // 3. 从上到下依次替换并累加行号偏移，保证后续 hunk 落在正确的新位置
        List<String> lines = new ArrayList<>(originalLines);
        int added = 0;
        int removed = 0;
        List<LineRange> postEditRanges = new ArrayList<>(resolved.size());
        List<LineChange> changes = new ArrayList<>(resolved.size());
        for (ResolvedHunk item : resolved) {
            Hunk hunk = item.getHunk();
            int oldCount = item.getLocated().getMatchedOldCount();
            int position = item.getOrigStart() + added - removed;
            int[] changedSpan = changedOldSpan(hunk, item.getOrigStart(), oldCount);
            List<String> replacement = buildReplacement(lines, position, hunk, item.getLocated());
            changes.add(new LineChange(changedSpan[0], changedSpan[1], replacement.size() - oldCount));
            replaceLines(lines, position, oldCount, replacement);
            postEditRanges.add(toPostEditRange(position, replacement.size()));
            removed += oldCount;
            added += replacement.size();
        }
        return finishPatchedText(lines, format, added, removed, postEditRanges, changes);
    }

    /** 构造替换后的新行列表：上下文行保留文件原样（不丢原缩进），新增行按命中档位按需重算缩进 */
    private static List<String> buildReplacement(List<String> lines, int position, Hunk hunk, LocatedHunk located) {
        if (located.isNonBlankDrift()) {
            return buildNonBlankDriftReplacement(lines, position, hunk, located);
        }

        // 逐条处理 ' '/'-'/'+'：上下文直接抄原文件，'-' 消费旧行，'+' 按需要对齐到原文件基准缩进
        List<String> replacement = new ArrayList<>();
        int oldIndex = 0;
        for (Line line : hunk.ordered()) {
            switch (line.mark()) {
                case ' ' -> replacement.add(lines.get(position + oldIndex++));
                case '-' -> oldIndex++;
                default -> replacement.add(located.needsReindent()
                        ? ExactEditTextSupport.reindentLine(line.text(), located.getSearchBaseIndent(),
                                located.getFileBaseIndent())
                        : line.text());
            }
        }
        return replacement;
    }

    /**
     * 档位 5 空行漂移匹配落盘：按非空行序列与文件实际区间对齐，保留上下文间原有空行，仅删改真正命中的行
     */
    private static List<String> buildNonBlankDriftReplacement(List<String> lines, int position, Hunk hunk,
            LocatedHunk located) {
        List<String> replacement = new ArrayList<>();
        int spanLimit = located.getMatchedOldCount();
        int fileIdx = 0;
        char prevMark = ' ';

        // 沿着原文件命中窗口同步推进：'+' 直接写入，空行按匹配消费，非空行先决定是否保留中间漂移的空行再消费对齐行
        for (Line line : hunk.ordered()) {
            char mark = line.mark();
            if (mark == '+') {
                replacement.add(located.needsReindent()
                        ? ExactEditTextSupport.reindentLine(line.text(), located.getSearchBaseIndent(),
                                located.getFileBaseIndent())
                        : line.text());
                prevMark = mark;
                continue;
            }
            if (line.text().isBlank()) {
                fileIdx = consumeMatchingBlank(lines, position, fileIdx, spanLimit, mark, replacement);
                prevMark = mark;
                continue;
            }
            fileIdx = copySkippedBlanks(lines, position, fileIdx, spanLimit, mark == ' ' || prevMark != '-',
                    replacement);
            fileIdx = consumeAlignedLine(lines, position, fileIdx, spanLimit, mark, replacement);
            prevMark = mark;
        }
        return replacement;
    }

    private static int consumeMatchingBlank(List<String> lines, int position, int fileIdx, int spanLimit,
            char mark, List<String> replacement) {
        if (fileIdx >= spanLimit || !lines.get(position + fileIdx).isBlank()) return fileIdx;
        if (mark == ' ') replacement.add(lines.get(position + fileIdx));
        return fileIdx + 1;
    }

    private static int copySkippedBlanks(List<String> lines, int position, int fileIdx, int spanLimit,
            boolean preserve, List<String> replacement) {
        int idx = fileIdx;
        while (idx < spanLimit && lines.get(position + idx).isBlank()) {
            if (preserve) replacement.add(lines.get(position + idx));
            idx++;
        }
        return idx;
    }

    private static int consumeAlignedLine(List<String> lines, int position, int fileIdx, int spanLimit,
            char mark, List<String> replacement) {
        if (fileIdx >= spanLimit) return fileIdx;
        if (mark == ' ') replacement.add(lines.get(position + fileIdx));
        return fileIdx + 1;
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
        String text = format.getBom() + String.join("\n", lines)
                + (format.isTrailingNewline() && !lines.isEmpty() ? "\n" : "");
        return new PatchedText(text.replace("\n", format.getEol()), added, removed, List.copyOf(postEditRanges),
                List.copyOf(changes));
    }

    /**
     * 计算 hunk 真正删改的原文件 1-based 行区间，避免把未改动的上下文行误算为未读区
     */
    private static int[] changedOldSpan(Hunk hunk, int originalPosition, int oldCount) {
        // 扫描 ordered 记录所有 '-' 删行和独立纯 '+' 插入锚点的最小/最大原文件行号
        List<Line> ordered = hunk.ordered();
        int oldOffset = 0;
        int first = Integer.MAX_VALUE;
        int last = 0;
        for (int i = 0; i < ordered.size(); i++) {
            char mark = ordered.get(i).mark();
            if (mark == ' ') {
                oldOffset++;
                continue;
            }
            if (mark == '-') {
                int lineNo = originalPosition + oldOffset + 1;
                first = Math.min(first, lineNo);
                last = Math.max(last, lineNo);
                oldOffset++;
                continue;
            }
            // 紧贴 '-' 的 '+' 属于同行替换，不必重复把锚点算进去；纯新增行才需要挂靠附近原行
            boolean pairedWithDelete = (i > 0 && ordered.get(i - 1).mark() == '-')
                    || (i + 1 < ordered.size() && ordered.get(i + 1).mark() == '-');
            if (pairedWithDelete) continue;
            int anchor = oldOffset == 0 && oldCount > 0 ? originalPosition + 1
                    : Math.max(1, originalPosition + oldOffset);
            first = Math.min(first, anchor);
            last = Math.max(last, anchor);
        }
        if (first <= last) {
            return new int[] {first, last};
        }

        // 兜底：若整个 hunk 只有上下文行，回退成整段旧行范围
        int fallbackStart = oldCount == 0 ? Math.max(1, originalPosition) : originalPosition + 1;
        int fallbackEnd = Math.max(fallbackStart, originalPosition + oldCount);
        return new int[] {fallbackStart, fallbackEnd};
    }

    @Getter
    static class PatchedText {

        private final String text; // 还原 BOM 与原换行符后的完整新文本
        private final int added; // 写入的新行数
        private final int removed; // 被替换的旧行数
        private final List<LineRange> postEditRanges; // 修改后变更行段列表
        private final List<LineChange> changes; // 供 ReadGuard 同步偏移的行变更记录

        PatchedText(String text, int added, int removed, List<LineRange> postEditRanges, List<LineChange> changes) {
            this.text = text;
            this.added = added;
            this.removed = removed;
            this.postEditRanges = postEditRanges;
            this.changes = changes;
        }

        List<String> lineRanges() {
            return postEditRanges.stream()
                    .map(r -> r.start() == r.end() ? "L" + r.start() : "L" + r.start() + "-L" + r.end()).toList();
        }
    }

    @Getter
    private static class ResolvedHunk {

        private final int index; // hunk 在补丁中的原始下标
        private final Hunk hunk; // hunk 定义
        private final LocatedHunk located; // 在原文件行表上的定位结果
        private final int origStart; // 原文件起始行索引（0-based）
        private final int origEnd; // 原文件结束行索引（不含）

        private ResolvedHunk(int index, Hunk hunk, LocatedHunk located, int origStart, int origEnd) {
            this.index = index;
            this.hunk = hunk;
            this.located = located;
            this.origStart = origStart;
            this.origEnd = origEnd;
        }
    }

    @Getter
    private static class TextFormat {

        private final String bom; // UTF-8 BOM 前缀（无则为空串）
        private final String eol; // 主导换行符
        private final boolean trailingNewline; // 原文末尾是否以换行符结束

        private TextFormat(String bom, String eol, boolean trailingNewline) {
            this.bom = bom;
            this.eol = eol;
            this.trailingNewline = trailingNewline;
        }
    }
}
