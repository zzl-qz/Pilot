package com.pilot.core.tool.runtime;

import com.pilot.core.tool.runtime.ReadGuard.LineChange;
import com.pilot.core.tool.runtime.ReadGuard.LineRange;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 编辑行区间安全校验与行号平移辅助：校验待替换行段是否已读、应用紧邻边缘柔化容差、
 * 合并相近缺失区间生成补读指引，并在精确编辑后平移已读行区间
 */
final class ReadEditRangeChecker {

    static final int MIN_SUGGESTED_READ_LINES = 80; // 未读拦截建议单次补读的最小行数，避免诱导微读
    private static final int MISSING_MERGE_GAP_LINES = 150; // 未读拦截合并相近缺失区间的最大行距
    private static final int SUGGESTED_CONTEXT_PADDING = 10; // 建议补读窗口的前后上下文余量行数

    private ReadEditRangeChecker() {
    }

    static String formatUnreadFileMessage(Path file) {
        return file.getFileName() + " 尚未读取，请先 read_file(start_line=1, line_count=" + MIN_SUGGESTED_READ_LINES
                + ") 核对，再提交修改。";
    }

    /**
     * 校验变更行段是否被已读区间覆盖，存在未读区间时返回合并后的补读提示；全部放行返回空串
     */
    static String checkRanges(Path file, List<LineRange> observed, List<LineChange> changes,
                              boolean allowBoundaryGrace) {
        List<LineRange> missingSpans = collectMissingSpans(observed, changes, allowBoundaryGrace);
        if (missingSpans.isEmpty()) {
            return "";
        }
        List<LineRange> merged = mergeNearbySpans(missingSpans);
        List<String> reads = new ArrayList<>(merged.size());
        for (LineRange span : merged) {
            int start = span.start();
            int count = Math.max(MIN_SUGGESTED_READ_LINES, span.end() - start + 1 + SUGGESTED_CONTEXT_PADDING);
            reads.add("read_file(start_line=" + start + ", line_count=" + count + ")");
        }
        String hint = reads.size() == 1
                ? "请先 " + reads.getFirst() + " 核对，再提交修改。"
                : "涉及 " + reads.size() + " 处未读区间，请并行调用 " + String.join("、", reads) + " 一次核对，再提交修改。";
        return file.getFileName() + " 的替换涉及尚未读取的原文，" + hint;
    }

    /**
     * 按本次精确替换带来的行数增减平移已有已读区间，保持未读区域仍受保护
     */
    static List<LineRange> shiftObserved(List<LineRange> before, List<LineChange> changes) {
        if (changes == null || changes.isEmpty()) return List.copyOf(before);
        List<LineRange> shifted = new ArrayList<>(before.size());
        for (LineRange range : before) {
            LineRange next = shiftRange(range, changes);
            if (next != null) shifted.add(next);
        }
        return List.copyOf(shifted);
    }

    private static LineRange shiftRange(LineRange range, List<LineChange> changes) {
        int start = range.start();
        int end = range.end();
        for (LineChange change : changes) {
            if (change.start() > range.end()) break;
            if (change.end() < range.start()) start += change.lineDelta();
            end += change.lineDelta();
        }
        return end >= start ? new LineRange(start, end) : null;
    }

    private static List<LineRange> collectMissingSpans(List<LineRange> observed, List<LineChange> changes,
                                                       boolean allowBoundaryGrace) {
        List<LineRange> missing = new ArrayList<>();
        for (LineChange change : changes) {
            collectMissingForChange(observed, change, allowBoundaryGrace, missing);
        }
        missing.sort(Comparator.comparingInt(LineRange::start));
        return missing;
    }

    private static void collectMissingForChange(List<LineRange> observed, LineChange change, boolean allowBoundaryGrace,
                                                List<LineRange> missing) {
        for (LineRange uncovered : collectUncoveredSubSpans(observed, change)) {
            if (allowBoundaryGrace && isWithinAdjacentBoundary(observed, change, uncovered)) continue;
            missing.add(uncovered);
        }
    }

    private static List<LineRange> collectUncoveredSubSpans(List<LineRange> observed, LineChange change) {
        List<LineRange> uncovered = new ArrayList<>();
        int cursor = change.start();
        for (LineRange range : observed) {
            if (range.end() < cursor) {
                continue;
            }
            if (range.start() > change.end()) {
                break;
            }
            if (range.start() > cursor) {
                uncovered.add(new LineRange(cursor, range.start() - 1));
            }
            cursor = Math.max(cursor, range.end() + 1);
            if (cursor > change.end()) {
                break;
            }
        }
        if (cursor <= change.end()) {
            uncovered.add(new LineRange(cursor, change.end()));
        }
        return uncovered;
    }

    private static boolean isWithinAdjacentBoundary(List<LineRange> observed, LineChange change, LineRange uncovered) {
        // 严禁跨过两段已读区间之间的未读中段（例如只读 L1 与 L3 却替换 L1..L3）
        if (uncovered.start() > change.start() && uncovered.end() < change.end()) {
            return false;
        }
        for (LineRange range : observed) {
            if (uncovered.start() > range.end()
                    && uncovered.end() <= range.end() + ReadTracker.BOUNDARY_TOLERANCE_LINES) {
                return true;
            }
            if (uncovered.end() < range.start()
                    && uncovered.start() >= range.start() - ReadTracker.BOUNDARY_TOLERANCE_LINES) {
                return true;
            }
        }
        return false;
    }

    private static List<LineRange> mergeNearbySpans(List<LineRange> spans) {
        List<LineRange> merged = new ArrayList<>();
        for (LineRange span : spans) {
            if (merged.isEmpty()) {
                merged.add(span);
                continue;
            }
            LineRange last = merged.getLast();
            if (span.start() <= last.end() + MISSING_MERGE_GAP_LINES) {
                merged.set(merged.size() - 1, new LineRange(last.start(), Math.max(last.end(), span.end())));
            } else {
                merged.add(span);
            }
        }
        return merged;
    }
}
